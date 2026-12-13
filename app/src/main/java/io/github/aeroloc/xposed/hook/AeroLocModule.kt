package io.github.aeroloc.xposed.hook

import android.content.SharedPreferences
import android.util.Log
import java.util.Locale
import io.github.aeroloc.xposed.data.ConfigKeys
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Executable
import java.util.concurrent.ConcurrentHashMap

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
    }

    private val configState = HookConfigState()
    private val activeHandles = ConcurrentHashMap<String, XposedInterface.HookHandle>()

    @Volatile
    private var processName: String = ""

    @Volatile
    private var isSystemServerProcess: Boolean = false

    @Volatile
    private var systemClassLoader: ClassLoader? = null

    @Volatile
    private var phoneClassLoader: ClassLoader? = null

    @Volatile
    private var remotePrefs: SharedPreferences? = null

    @Volatile
    private var prefListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        processName = param.processName
        isSystemServerProcess = param.isSystemServer
        log(Log.INFO, TAG, "Loaded AeroLoc in process=$processName (systemServer=$isSystemServerProcess, api=$apiVersion)")
        attachRemotePreferences()
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        isSystemServerProcess = true
        systemClassLoader = param.classLoader
        if (remotePrefs == null) {
            attachRemotePreferences()
        }
        log(Log.INFO, TAG, "onSystemServerStarting: installing framework-level hooks")
        val specs = SystemServerHooks.buildSpecs(
            classLoader = param.classLoader,
            configState = configState,
            dynamicInstaller = { dynamicSpecs ->
                installSpecs(dynamicSpecs, existingHandles = emptyMap())
            }
        ) { priority, tag, msg ->
            log(priority, tag, msg)
        }
        installSpecs(specs, existingHandles = emptyMap())
        deoptimizeTargets(SystemServerHooks.collectDeoptimizeTargets(param.classLoader))
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (remotePrefs == null) {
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
        val lpmRefs = if (isSystemServerProcess) {
            SystemServerHooks.exportFrameworkRefs()
        } else {
            ArrayList()
        }
        SystemServerHooks.shutdown()
        PhoneHooks.shutdown()
        detachRemotePreferences()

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
        log(Log.INFO, TAG, "onHotReloaded: restoring state in process=$processName, oldHandles=${param.oldHookHandles.size}")

        val saved = param.savedInstanceState as? Map<*, *>
        if (saved != null) {
            systemClassLoader = saved[STATE_SYSTEM_CL] as? ClassLoader
            phoneClassLoader = saved[STATE_PHONE_CL] as? ClassLoader
            configState.restoreFromNeutralMap(saved)
        }

        val fallbackCl = param.oldHookHandles.firstOrNull()?.executable?.declaringClass?.classLoader
            ?: Thread.currentThread().contextClassLoader
        if (isSystemServerProcess && systemClassLoader == null) {
            systemClassLoader = fallbackCl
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
            deoptimizeTargets(SystemServerHooks.collectDeoptimizeTargets(sysCl))
            val savedLpms = saved?.get(STATE_LPM_INSTANCES) as? List<*>
            if (!savedLpms.isNullOrEmpty()) {
                SystemServerHooks.rebuildTrackedRegistrations(savedLpms, sysCl) { priority, tag, msg ->
                    log(priority, tag, msg)
                }
            }
        }

        log(
            Log.INFO,
            TAG,
            "onHotReloaded complete: active=${activeHandles.size}, unhookedObsolete=$unhookedCount"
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
                "lat=${String.format(Locale.US, "%.6f", s.latitude)}, lng=${String.format(Locale.US, "%.6f", s.longitude)}, " +
                "blockCell=${s.blockCellInfo}, blockWifi=${s.blockWifiScan}, " +
                "spoofSystemNlp=${s.spoofSystemNlp}, rev=${s.revision}"
        )
    }

    private fun attachRemotePreferences() {
        runCatching {
            val prefs = getRemotePreferences(ConfigKeys.PREFS_GROUP)
            remotePrefs = prefs
            configState.updateFromPreferences(prefs)
            logConfigSummary("init:$processName")
            // Atomic single-key JSON snapshot / live packet delivery (zero coordinate tearing)
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
                runCatching {
                    when (key) {
                        ConfigKeys.KEY_LIVE_PACKET -> configState.applyLivePacketJson(
                            sp.getString(ConfigKeys.KEY_LIVE_PACKET, null)
                        )
                        ConfigKeys.KEY_CONFIG_SNAPSHOT -> configState.applyConfigSnapshotJson(
                            sp.getString(ConfigKeys.KEY_CONFIG_SNAPSHOT, null)
                        )
                        else -> configState.updateSingleKey(sp, key)
                    }
                    logConfigSummary("change:$key")
                }.onFailure { err ->
                    log(Log.WARN, TAG, "Failed to apply remote preference key=$key: ${err.message}")
                }
            }
            prefListener = listener
            prefs.registerOnSharedPreferenceChangeListener(listener)
        }.onFailure { err ->
            log(Log.WARN, TAG, "RemotePreferences unavailable: ${err.message}")
        }
    }

    private fun detachRemotePreferences() {
        val prefs = remotePrefs
        val listener = prefListener
        if (prefs != null && listener != null) {
            runCatching { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        prefListener = null
        remotePrefs = null
    }
}
