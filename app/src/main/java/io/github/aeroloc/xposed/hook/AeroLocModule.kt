package io.github.aeroloc.xposed.hook

import android.os.Process
import android.util.Log
import io.github.aeroloc.xposed.data.ConfigKeys
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Single libxposed API 102 entry class for AeroLoc.
 * Supports SELinux-enforcing atomic RemotePreferences sync, ART deoptimization, and full atomic Hot Reload.
 */
class AeroLocModule : XposedModule() {

    companion object {
        private const val TAG = "AeroLocModule"
        private const val STATE_PROCESS_NAME = "process_name"
        private const val STATE_IS_SYSTEM_SERVER = "is_system_server"
        private const val STATE_SYSTEM_CL = "system_class_loader"
        private const val STATE_PHONE_CL = "phone_class_loader"
        private const val STATE_LPM_INSTANCES = "lpm_instances"
        private const val COLD_START_WATCHDOG_DELAY_MS = 6000L
        private const val MAX_STARTUP_CHECKS = 5
    }

    private val configState = HookConfigState()
    private val preferences = HookPreferences(configState) { key, error ->
        if (error == null) {
            logConfigSummary("change:$key")
        } else {
            log(Log.WARN, TAG, "Failed to apply remote preference key=$key: ${error.message}")
        }
    }
    private val activeHandles = ConcurrentHashMap<String, XposedInterface.HookHandle>()
    private val systemInstallLock = Any()

    @Volatile
    private var processName: String = ""

    @Volatile
    private var isSystemServerProcess: Boolean = false

    @Volatile
    private var systemHooksInstalled: Boolean = false

    @Volatile
    private var moduleRetired: Boolean = false

    @Volatile
    private var watchdogExecutor: ScheduledExecutorService? = null

    @Volatile
    private var systemClassLoader: ClassLoader? = null

    @Volatile
    private var phoneClassLoader: ClassLoader? = null

    private var lateStartAtMs: Long? = null
    private val systemReady: Boolean get() = systemHooksInstalled && preferences.connected

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        processName = param.processName
        isSystemServerProcess = param.isSystemServer
        moduleRetired = false
        log(Log.INFO, TAG, "Loaded AeroLoc in process=$processName (systemServer=$isSystemServerProcess, api=$apiVersion)")
        if (param.isSystemServer) {
            val startElapsedMs = runCatching { Process.getStartElapsedRealtime() }.getOrDefault(0L)
            if (HookConfigState.isSuspectedSoftReboot(startElapsedMs)) lateStartAtMs = System.currentTimeMillis()
            log(Log.INFO, TAG, "System start elapsed=${startElapsedMs}ms, late=${lateStartAtMs != null}")
        }
        attachRemotePreferences()
        if (param.isSystemServer) scheduleColdStartWatchdog()
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        isSystemServerProcess = true
        log(Log.INFO, TAG, "onSystemServerStarting: installing framework-level hooks")
        if (!preferences.connected) attachRemotePreferences()
        installSystemServerHooks(param.classLoader, allowDeopt = true)
        if (systemReady) shutdownWatchdog()
    }

    private fun installSystemServerHooks(classLoader: ClassLoader, allowDeopt: Boolean) {
        synchronized(systemInstallLock) {
            if (moduleRetired || systemHooksInstalled) return
            systemClassLoader = classLoader
            val specs = SystemServerHooks.buildSpecs(
                classLoader = classLoader,
                configState = configState,
                dynamicInstaller = { dynamicSpecs ->
                    installSpecs(dynamicSpecs, existingHandles = emptyMap())
                }
            ) { priority, tag, msg ->
                log(priority, tag, msg)
            }
            // An earlier attempt may have installed only part of the framework hooks.
            installSpecs(specs.filterNot { activeHandles.containsKey(it.id) }, existingHandles = emptyMap())
            systemHooksInstalled = hasLocationHooks(specs)

            if (allowDeopt) {
                val fwName = runCatching { frameworkName }.getOrNull()
                val fwCode = runCatching { frameworkVersionCode }.getOrDefault(0L)
                if (SystemServerHooks.shouldSkipDeoptimizeForFramework(fwName, fwCode)) {
                    log(
                        Log.INFO,
                        TAG,
                        "Skipping deoptimizeTargets on $fwName (versionCode=$fwCode < 3120) to avoid legacy LSPlant kAccMemorySharedMethod issue"
                    )
                } else {
                    deoptimizeTargets(SystemServerHooks.collectDeoptimizeTargets(classLoader))
                }
            }
        }
    }

    private fun hasLocationHooks(specs: List<HookSpec>): Boolean = specs.any { spec ->
        val owner = spec.executable.declaringClass.name
        spec.executable is Method && activeHandles.containsKey(spec.id) &&
            (owner == "com.android.server.location.LocationManagerService" ||
                owner.startsWith("com.android.server.location.provider.LocationProviderManager"))
    }

    private fun scheduleColdStartWatchdog() {
        shutdownWatchdog()
        val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "AeroLoc-ColdStartWatchdog").apply { isDaemon = true }
        }
        watchdogExecutor = executor
        var attempts = 0
        executor.scheduleWithFixedDelay({
            attempts++
            try {
                if (moduleRetired || systemReady) return@scheduleWithFixedDelay
                if (!preferences.connected) attachRemotePreferences()
                if (!systemHooksInstalled) {
                    recoverServicesClassLoader()?.let { installSystemServerHooks(it, allowDeopt = false) }
                }
                log(
                    if (systemReady) Log.INFO else Log.WARN, TAG,
                    "Startup check $attempts/$MAX_STARTUP_CHECKS: locationHooks=$systemHooksInstalled, " +
                        "preferences=${preferences.connected}, suspended=${configState.isSoftRebootFuseTripped}"
                )
            } catch (t: Throwable) {
                runCatching { log(Log.ERROR, TAG, "Cold-start watchdog failed", t) }
            } finally {
                if (moduleRetired || systemReady || attempts >= MAX_STARTUP_CHECKS) shutdownWatchdog()
            }
        }, COLD_START_WATCHDOG_DELAY_MS, COLD_START_WATCHDOG_DELAY_MS, TimeUnit.MILLISECONDS)
    }

    private fun recoverServicesClassLoader(): ClassLoader? {
        return runCatching {
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            listOf("location", "activity").firstNotNullOfOrNull { name ->
                runCatching {
                    val loader = getService.invoke(null, name)?.javaClass?.classLoader
                        ?: return@firstNotNullOfOrNull null
                    Class.forName("com.android.server.location.provider.LocationProviderManager", false, loader)
                    loader
                }.getOrNull()
            }
        }.getOrNull()
    }

    private fun shutdownWatchdog() {
        // ScheduledThreadPoolExecutor cancels periodic tasks on shutdown without interrupting a hook install.
        watchdogExecutor?.shutdown()
        watchdogExecutor = null
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (!preferences.connected) {
            attachRemotePreferences()
        }
        if (param.packageName == "com.android.phone") {
            phoneClassLoader = param.classLoader
            log(Log.INFO, TAG, "onPackageReady(com.android.phone): installing telephony anti-correction hooks")
            val specs = PhoneHooks.buildSpecs(param.classLoader, configState) { priority, tag, msg ->
                log(priority, tag, msg)
            }
            installSpecs(specs, existingHandles = emptyMap())
        }
    }

    /**
     * API 102 Hot Reloading (runs in OLD module generation).
     * Exports live framework LocationProviderManager refs, stops background threads,
     * unregisters listeners, clears reflection caches & references, and saves ONLY classloader-neutral state.
     */
    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
        log(Log.INFO, TAG, "onHotReloading: preparing retirement for process=$processName")
        synchronized(systemInstallLock) {
            moduleRetired = true
            shutdownWatchdog()
        }
        val lpmRefs = if (isSystemServerProcess) {
            SystemServerHooks.exportFrameworkRefs()
        } else {
            ArrayList()
        }
        SystemServerHooks.shutdown()
        PhoneHooks.shutdown()
        preferences.close()

        val savedState = HashMap<String, Any?>()
        savedState[STATE_PROCESS_NAME] = processName
        savedState[STATE_IS_SYSTEM_SERVER] = isSystemServerProcess
        savedState[STATE_SYSTEM_CL] = systemClassLoader
        savedState[STATE_PHONE_CL] = phoneClassLoader
        if (lpmRefs.isNotEmpty()) {
            savedState[STATE_LPM_INSTANCES] = lpmRefs
        }
        configState.writeToNeutralMap(savedState)

        param.setSavedInstanceState(savedState)

        activeHandles.clear()
        systemClassLoader = null
        phoneClassLoader = null
        return true
    }

    /**
     * API 102 Hot Reloaded (runs in NEW module generation).
     * Atomically replaces matching hooks by deterministic ID, unhooks obsolete ones, installs new ones,
     * deoptimizes critical framework callers, and rebuilds tracked LocationProviderManager registrations.
     */
    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        processName = param.processName
        isSystemServerProcess = param.isSystemServer
        moduleRetired = false
        log(Log.INFO, TAG, "onHotReloaded: restoring state in process=$processName, oldHandles=${param.oldHookHandles.size}")

        val saved = param.savedInstanceState as? Map<*, *>
        if (saved != null) {
            systemClassLoader = saved[STATE_SYSTEM_CL] as? ClassLoader
            phoneClassLoader = saved[STATE_PHONE_CL] as? ClassLoader
            configState.restoreFromNeutralMap(saved)
        }
        if (configState.isSoftRebootFuseTripped) {
            configState.clearSoftRebootFuse()
            log(Log.INFO, TAG, "onHotReloaded cleared soft-reboot fuse and restored location spoofing")
        }

        val fallbackCl = param.oldHookHandles.firstOrNull()?.executable?.declaringClass?.classLoader
            ?: Thread.currentThread().contextClassLoader
        if (isSystemServerProcess && systemClassLoader == null) {
            systemClassLoader = recoverServicesClassLoader() ?: fallbackCl
            log(Log.WARN, TAG, "Recovered fallback systemClassLoader during hot reload")
        }
        if (processName == "com.android.phone" && phoneClassLoader == null) {
            phoneClassLoader = fallbackCl
            log(Log.WARN, TAG, "Recovered fallback phoneClassLoader during hot reload")
        }

        attachRemotePreferences()

        val desiredSpecs = mutableListOf<HookSpec>()
        val sysCl = systemClassLoader
        if (isSystemServerProcess && sysCl != null) {
            desiredSpecs.addAll(
                SystemServerHooks.buildSpecs(
                    classLoader = sysCl,
                    configState = configState,
                    dynamicInstaller = { dynamicSpecs ->
                        installSpecs(dynamicSpecs, existingHandles = emptyMap())
                    }
                ) { priority, tag, msg ->
                    log(priority, tag, msg)
                }
            )
        }
        val phCl = phoneClassLoader
        if (phCl != null && (processName == "com.android.phone" || !isSystemServerProcess)) {
            desiredSpecs.addAll(
                PhoneHooks.buildSpecs(phCl, configState) { priority, tag, msg ->
                    log(priority, tag, msg)
                }
            )
        }

        val oldById = HashMap<String, XposedInterface.HookHandle>()
        for (oldHandle in param.oldHookHandles) {
            val id = oldHandle.id
            if (id != null) {
                oldById[id] = oldHandle
            } else {
                runCatching { oldHandle.unhook() }
            }
        }

        installSpecs(desiredSpecs, existingHandles = oldById)

        val desiredIds = desiredSpecs.mapTo(HashSet()) { it.id }
        var unhookedCount = 0
        for ((oldId, oldHandle) in oldById) {
            if (oldId !in desiredIds) {
                runCatching {
                    oldHandle.unhook()
                    unhookedCount++
                }
            }
        }

        if (isSystemServerProcess && sysCl != null) {
            systemHooksInstalled = hasLocationHooks(desiredSpecs)
            val savedLpms = saved?.get(STATE_LPM_INSTANCES) as? List<*>
            if (!savedLpms.isNullOrEmpty()) {
                SystemServerHooks.rebuildTrackedRegistrations(savedLpms, sysCl) { priority, tag, msg ->
                    log(priority, tag, msg)
                }
            }
        }

        if (isSystemServerProcess && !systemReady) scheduleColdStartWatchdog()
        log(
            Log.INFO,
            TAG,
            "onHotReloaded complete: active=${activeHandles.size}, unhookedObsolete=$unhookedCount, " +
                "locationHooks=$systemHooksInstalled, preferences=${preferences.connected}"
        )
    }

    private fun deoptimizeTargets(targets: List<Executable>) {
        if (targets.isEmpty()) return
        var succeeded = 0
        for (executable in targets) {
            runCatching {
                if (deoptimize(executable)) {
                    succeeded++
                }
            }.onFailure { err ->
                log(
                    Log.WARN,
                    TAG,
                    "deoptimize failed for ${executable.declaringClass.name}#${executable.name}: ${err.message}"
                )
            }
        }
        log(Log.INFO, TAG, "Deoptimized $succeeded/${targets.size} framework methods")
    }

    private fun installSpecs(
        specs: List<HookSpec>,
        existingHandles: Map<String, XposedInterface.HookHandle>
    ) {
        var replacedCount = 0
        var freshCount = 0
        for (spec in specs) {
            runCatching {
                val oldHandle = existingHandles[spec.id]
                val handle = if (oldHandle != null) {
                    try {
                        val replaced = oldHandle.replaceHook(spec.hooker)
                        replacedCount++
                        replaced
                    } catch (err: Throwable) {
                        log(
                            Log.WARN,
                            TAG,
                            "replaceHook failed for ${spec.id} (${err.javaClass.simpleName}: ${err.message}); unhooking and reinstalling fresh"
                        )
                        runCatching { oldHandle.unhook() }
                        freshCount++
                        hook(spec.executable)
                            .setId(spec.id)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(spec.hooker)
                    }
                } else {
                    freshCount++
                    hook(spec.executable)
                        .setId(spec.id)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(spec.hooker)
                }
                activeHandles[spec.id] = handle
            }.onFailure { err ->
                log(Log.ERROR, TAG, "Failed to install/replace hook ${spec.id}", err)
            }
        }
        log(Log.INFO, TAG, "Hooks synced: replaced=$replacedCount, fresh=$freshCount, total=${activeHandles.size}")
    }

    private fun logConfigSummary(trigger: String) {
        val s = configState.snapshot
        log(
            Log.INFO,
            TAG,
            "Config[$trigger]: enabled=${s.enabled}, targets=${s.targetPackages.size}, " +
                "suspended=${configState.isSoftRebootFuseTripped}, " +
                "blockCell=${s.blockCellInfo}, blockWifi=${s.blockWifiScan}, " +
                "spoofSystemNlp=${s.spoofSystemNlp}, rev=${s.revision}"
        )
    }

    private fun attachRemotePreferences() {
        runCatching {
            preferences.connect(lateStartAtMs) { getRemotePreferences(ConfigKeys.PREFS_GROUP) }
            if (configState.isSoftRebootFuseTripped) {
                log(Log.WARN, TAG, "软重启保护已暂停定位，请在 AeroLoc 内切换开关或手动热重载系统框架。")
            }
            logConfigSummary("init:$processName")
        }.onFailure { err ->
            log(Log.WARN, TAG, "RemotePreferences unavailable: ${err.message}")
        }
    }
}
