package io.github.aeroloc.xposed.hook

import android.content.Context
import android.location.Location
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import io.github.aeroloc.xposed.model.CoordTransform
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Function

data class HookSpec(
    val id: String,
    val executable: Executable,
    val hooker: XposedInterface.Hooker
)

private class SubsystemMetrics {
    var installed: Int = 0
    var skipped: Int = 0

    override fun toString(): String = "$installed/$skipped"
}

private class HookMetrics {
    val lpm = SubsystemMetrics()
    val lms = SubsystemMetrics()
    val gnss = SubsystemMetrics()
    val telephony = SubsystemMetrics()
    val wifi = SubsystemMetrics()

    fun summary(totalSpecs: Int): String {
        return "Hook spec metrics (installed/skipped): total=$totalSpecs, " +
            "lpm=$lpm, lms=$lms, gnss=$gnss, telephony=$telephony, wifi=$wifi"
    }
}

object SystemServerHooks {
    private const val TAG = "AeroLoc.SystemServer"
    private const val FIX_PUSH_INTERVAL_MS = 1000L
    private const val FIX_STALE_THRESHOLD_MS = 900L
    private const val INITIAL_PUSH_DELAY_MS = 150L
    private const val HOT_RELOAD_GRACE_MS = 1500L
    private const val TELEPORT_RESET_LOW_SPEED_MAX_MPS = 0.05f
    private const val TELEPORT_RESET_LOW_SPEED_DIST_M = 25.0
    private const val TELEPORT_RESET_ANY_SPEED_DIST_M = 500.0
    private const val LEGACY_VECTOR_MIN_FIXED_CODE = 3120L
    private const val HIT_LOG_INTERVAL_MS = 10_000L
    private const val GMS_PACKAGE = "com.google.android.gms"
    private const val EMPTY_BSSID = "02:00:00:00:00:00"

    private val NONE = Any()

    private val LPM_DEOPTIMIZE_METHODS = setOf(
        "registerLocationRequest"
    )

    private val LMS_DEOPTIMIZE_METHODS = setOf(
        "registerLocationListener"
    )

    private data class MethodKey(
        val clazz: Class<*>,
        val name: String,
        val paramTypes: List<Class<*>>
    )

    private data class ArityMethodKey(
        val clazz: Class<*>,
        val name: String,
        val paramCount: Int
    )

    private data class FieldKey(
        val clazz: Class<*>,
        val name: String
    )

    private data class TrackedRegistration(
        val classLoader: ClassLoader,
        val providerName: String?,
        @Volatile var lastDeliveredMs: Long = 0L,
        @Volatile var initialPushScheduled: Boolean = false,
        @Volatile var hasDeliveredOnce: Boolean = false,
        @Volatile var lastAppliedLat: Double = Double.NaN,
        @Volatile var lastAppliedLng: Double = Double.NaN
    )

    private val trackedRegistrations: MutableMap<Any, TrackedRegistration> =
        Collections.synchronizedMap(WeakHashMap())

    private val transportToReg: MutableMap<Any, WeakReference<Any>> =
        Collections.synchronizedMap(WeakHashMap())

    private val seenLpms: MutableSet<Any> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    private val hookedWifiClassLoaders: MutableSet<ClassLoader> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    private val hitLogTimestamps = ConcurrentHashMap<String, Long>()
    private val methodCache = ConcurrentHashMap<MethodKey, Any>()
    private val arityMethodCache = ConcurrentHashMap<ArityMethodKey, Any>()
    private val fieldCache = ConcurrentHashMap<FieldKey, Any>()

    private val pusherLock = Any()

    @Volatile
    private var pusherThread: HandlerThread? = null

    @Volatile
    private var pusherHandler: Handler? = null

    @Volatile
    private var activeConfigState: HookConfigState? = null

    @Volatile
    private var frameworkClassLoader: ClassLoader? = null

    @Volatile
    private var cachedFgHandler: Handler? = null

    @Volatile
    private var hotReloadGraceUntilMs: Long = 0L

    @Volatile
    private var isShutDown: Boolean = false

    private val fgPushPending = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    internal var myPidProvider: () -> Int = { Process.myPid() }

    private val isPushingLocation = ThreadLocal<Boolean>()

    private val pusherRunnable = object : Runnable {
        override fun run() {
            if (isShutDown) return
            try {
                pushStaleFixes()
            } catch (t: Throwable) {
                runCatching { Log.e(TAG, "AeroLoc-FixPusher tick failed", t) }
            } finally {
                if (!isShutDown) {
                    pusherHandler?.postDelayed(this, FIX_PUSH_INTERVAL_MS)
                }
            }
        }
    }

    fun buildSpecs(
        classLoader: ClassLoader,
        configState: HookConfigState,
        dynamicInstaller: ((List<HookSpec>) -> Unit)? = null,
        logger: (Int, String, String) -> Unit
    ): List<HookSpec> {
        activeConfigState = configState
        frameworkClassLoader = classLoader
        ensureFixPusherStarted()

        val specs = mutableListOf<HookSpec>()
        val metrics = HookMetrics()
        collectLocationProviderManagerHooks(classLoader, configState, specs, metrics.lpm, logger)
        collectLocationManagerServiceHooks(classLoader, configState, specs, metrics.lms, logger)
        collectGnssHooks(classLoader, configState, specs, metrics.gnss, logger)
        collectTelephonyRegistryHooks(classLoader, configState, specs, metrics.telephony, logger)
        collectWifiServiceHooks(classLoader, configState, specs, metrics.wifi, dynamicInstaller, logger)
        logger(Log.INFO, TAG, metrics.summary(specs.size))
        return specs
    }

    internal fun shouldSkipDeoptimizeForFramework(
        frameworkName: String?,
        frameworkVersionCode: Long
    ): Boolean {
        return frameworkName.equals("Vector", ignoreCase = true) &&
            frameworkVersionCode in 1L until LEGACY_VECTOR_MIN_FIXED_CODE
    }

    /**
     * Collects framework methods that should be explicitly deoptimized via libxposed API 102
     * to prevent Android 15-17 ART inlining from bypassing hooked callees.
     */
    fun collectDeoptimizeTargets(classLoader: ClassLoader): List<Executable> {
        val targets = LinkedHashSet<Executable>()

        val lpmClass = loadClassOrNull(
            classLoader,
            "com.android.server.location.provider.LocationProviderManager"
        )
        if (lpmClass != null) {
            var cur: Class<*>? = lpmClass
            while (cur != null && cur != Any::class.java) {
                safeDeclaredMethods(cur)
                    .filter { !Modifier.isAbstract(it.modifiers) && it.name in LPM_DEOPTIMIZE_METHODS }
                    .forEach { targets.add(it) }
                cur = cur.superclass
            }
        }

        val lmsClass = loadClassOrNull(
            classLoader,
            "com.android.server.location.LocationManagerService"
        )
        if (lmsClass != null) {
            safeDeclaredMethods(lmsClass)
                .filter { !Modifier.isAbstract(it.modifiers) && it.name in LMS_DEOPTIMIZE_METHODS }
                .forEach { targets.add(it) }
        }

        return ArrayList(targets)
    }

    /**
     * Exports strong references to currently alive framework LocationProviderManager instances
     * (classloader-neutral framework objects) so they survive API 102 hot reload.
     */
    fun exportFrameworkRefs(): ArrayList<Any> {
        return synchronized(seenLpms) {
            ArrayList<Any>(seenLpms.size).apply {
                for (lpm in seenLpms) {
                    if (lpm != null) add(lpm)
                }
            }
        }
    }

    /**
     * Reflectively scans `mRegistrations` on each exported LocationProviderManager instance
     * and repopulates [trackedRegistrations] and [transportToReg] immediately after hot reload.
     */
    fun rebuildTrackedRegistrations(
        lpmInstances: List<*>?,
        classLoader: ClassLoader,
        logger: (Int, String, String) -> Unit
    ) {
        if (lpmInstances.isNullOrEmpty()) return
        frameworkClassLoader = classLoader
        val now = SystemClock.elapsedRealtime()
        hotReloadGraceUntilMs = now + HOT_RELOAD_GRACE_MS

        var lpmCount = 0
        var rebuiltCount = 0
        for (lpm in lpmInstances) {
            if (lpm == null) continue
            seenLpms.add(lpm)
            lpmCount++
            val providerName = extractProviderName(lpm)
            val regs = extractRegistrationsFromLpm(lpm)
            for (reg in regs) {
                if (reg == null) continue
                recordTransportMapping(reg)
                if (reg.javaClass.simpleName == "GetCurrentLocationListenerRegistration") continue
                if (isInProcessSystemServerRegistration(reg)) continue
                trackedRegistrations[reg] = TrackedRegistration(
                    classLoader = classLoader,
                    providerName = providerName,
                    lastDeliveredMs = now,
                    initialPushScheduled = true
                )
                rebuiltCount++
            }
        }
        logger(
            Log.INFO,
            TAG,
            "Rebuilt tracked registrations after hot reload: lpms=$lpmCount, registrations=$rebuiltCount"
        )
    }

    private fun extractRegistrationsFromLpm(lpm: Any): List<Any> {
        return runCatching {
            val regField = findFieldInHierarchy(lpm.javaClass, "mRegistrations") ?: return@runCatching emptyList()
            val lockObj = resolveLpmLock(lpm) ?: return@runCatching emptyList()
            synchronized(lockObj) {
                val raw = regField.get(lpm) ?: return@synchronized emptyList()
                when (raw) {
                    is Map<*, *> -> raw.values.filterNotNull()
                    is Collection<*> -> raw.filterNotNull()
                    else -> emptyList()
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun resolveLpmLock(lpm: Any?): Any? {
        if (lpm == null) return null
        return findFieldInHierarchy(lpm.javaClass, "mMultiplexerLock")
            ?.let { runCatching { it.get(lpm) }.getOrNull() }
            ?: findFieldInHierarchy(lpm.javaClass, "mLock")
                ?.let { runCatching { it.get(lpm) }.getOrNull() }
    }

    /**
     * Stops the 1 Hz FixPusher HandlerThread, cancels pending callbacks,
     * and clears all tracked registration entries and reflection caches before module retirement.
     */
    fun shutdown() {
        synchronized(pusherLock) {
            isShutDown = true
            pusherHandler?.removeCallbacksAndMessages(null)
            pusherHandler = null
            runCatching { pusherThread?.quitSafely() }
            pusherThread = null
            activeConfigState = null
            frameworkClassLoader = null
            cachedFgHandler = null
            hotReloadGraceUntilMs = 0L
            fgPushPending.set(false)
            synchronized(trackedRegistrations) {
                trackedRegistrations.clear()
            }
            synchronized(transportToReg) {
                transportToReg.clear()
            }
            synchronized(seenLpms) {
                seenLpms.clear()
            }
            synchronized(hookedWifiClassLoaders) {
                hookedWifiClassLoaders.clear()
            }
            hitLogTimestamps.clear()
            methodCache.clear()
            arityMethodCache.clear()
            fieldCache.clear()
        }
    }

    private fun ensureFixPusherStarted() {
        synchronized(pusherLock) {
            isShutDown = false
            if (pusherThread?.isAlive == true && pusherHandler != null) return
            val thread = HandlerThread("AeroLoc-FixPusher").apply {
                isDaemon = true
                setUncaughtExceptionHandler { t, err ->
                    runCatching { Log.e(TAG, "Uncaught throwable on ${t.name}", err) }
                }
                start()
            }
            val handler = Handler(thread.looper)
            pusherThread = thread
            pusherHandler = handler
            handler.postDelayed(pusherRunnable, FIX_PUSH_INTERVAL_MS)
        }
    }

    private fun resolveFgHandler(classLoader: ClassLoader): Handler? {
        cachedFgHandler?.let { return it }
        val resolved = runCatching {
            val fgClass = Class.forName("com.android.server.FgThread", false, classLoader)
            val getHandler = findMethodInHierarchy(fgClass, "getHandler")
                ?: fgClass.getDeclaredMethod("getHandler").apply { isAccessible = true }
            getHandler.invoke(null) as? Handler
        }.getOrNull()
        if (resolved != null) {
            cachedFgHandler = resolved
        }
        return resolved
    }

    internal fun shouldResetLastDeliveredLocation(
        hasDeliveredOnce: Boolean,
        prevLat: Double,
        prevLng: Double,
        targetLat: Double,
        targetLng: Double,
        speedMps: Float
    ): Boolean {
        if (!hasDeliveredOnce || !prevLat.isFinite() || !prevLng.isFinite()) {
            return true
        }
        if (!targetLat.isFinite() || !targetLng.isFinite()) {
            return false
        }
        val distMeters = CoordTransform.haversineMeters(prevLat, prevLng, targetLat, targetLng)
        if (distMeters > TELEPORT_RESET_ANY_SPEED_DIST_M) {
            return true
        }
        return speedMps.isFinite() &&
            speedMps <= TELEPORT_RESET_LOW_SPEED_MAX_MPS &&
            distMeters > TELEPORT_RESET_LOW_SPEED_DIST_M
    }

    internal fun isInProcessSystemServerIdentity(identity: Any?): Boolean {
        if (identity == null) return false
        val isMyProcessResult = runCatching {
            findMethodInHierarchy(identity.javaClass, "isMyProcess")?.invoke(identity) as? Boolean
        }.getOrNull()
        if (isMyProcessResult != null) {
            return isMyProcessResult
        }
        val identityPid = runCatching {
            findMethodInHierarchy(identity.javaClass, "getPid")?.invoke(identity) as? Int
        }.getOrNull() ?: return false
        return identityPid == myPidProvider()
    }

    internal fun isInProcessSystemServerRegistration(registration: Any?): Boolean {
        if (registration == null) return false
        val identity = runCatching {
            findMethodInHierarchy(registration.javaClass, "getIdentity")?.invoke(registration)
        }.getOrNull() ?: return false
        return isInProcessSystemServerIdentity(identity)
    }

    private fun pushStaleFixes() {
        val now = SystemClock.elapsedRealtime()
        if (now < hotReloadGraceUntilMs) return
        val cfg = activeConfigState?.snapshot ?: return
        if (!cfg.enabled) return

        val snapshotEntries: List<Pair<Any, TrackedRegistration>> = synchronized(trackedRegistrations) {
            if (trackedRegistrations.isEmpty()) return
            ArrayList<Pair<Any, TrackedRegistration>>(trackedRegistrations.size).apply {
                for ((reg, tracked) in trackedRegistrations) {
                    if (reg != null) add(reg to tracked)
                }
            }
        }

        var anyCandidate = false
        for ((reg, tracked) in snapshotEntries) {
            if (isInProcessSystemServerRegistration(reg)) continue
            val callerPkg = extractPackageNameFromRegistration(reg, cfg)
            if (!cfg.isTarget(callerPkg)) continue
            val targetCoord = cfg.resolveCoord(callerPkg)
            val needsReset = shouldResetLastDeliveredLocation(
                hasDeliveredOnce = tracked.hasDeliveredOnce,
                prevLat = tracked.lastAppliedLat,
                prevLng = tracked.lastAppliedLng,
                targetLat = targetCoord.latitude,
                targetLng = targetCoord.longitude,
                speedMps = cfg.speed
            )
            if (needsReset || now - tracked.lastDeliveredMs >= FIX_STALE_THRESHOLD_MS) {
                anyCandidate = true
                break
            }
        }
        if (!anyCandidate) return

        val cl = frameworkClassLoader ?: snapshotEntries.firstOrNull()?.second?.classLoader ?: return
        val targetHandler = resolveFgHandler(cl) ?: pusherHandler ?: return
        if (!fgPushPending.compareAndSet(false, true)) return
        val posted = targetHandler.post {
            try {
                if (isShutDown) return@post
                pushStaleFixesOnTargetThread(cl)
            } catch (t: Throwable) {
                runCatching { Log.e(TAG, "FixPusher execution on target thread failed", t) }
            } finally {
                fgPushPending.set(false)
            }
        }
        if (!posted) {
            fgPushPending.set(false)
        }
    }

    private fun pushStaleFixesOnTargetThread(fallbackCl: ClassLoader) {
        if (SystemClock.elapsedRealtime() < hotReloadGraceUntilMs) return
        val cfg = activeConfigState?.snapshot ?: return
        if (!cfg.enabled) return

        val snapshotEntries: List<Pair<Any, TrackedRegistration>> = synchronized(trackedRegistrations) {
            if (trackedRegistrations.isEmpty()) return
            ArrayList<Pair<Any, TrackedRegistration>>(trackedRegistrations.size).apply {
                for ((reg, tracked) in trackedRegistrations) {
                    if (reg != null) add(reg to tracked)
                }
            }
        }

        val targetLpms = IdentityHashMap<Any, Boolean>()
        for ((reg, _) in snapshotEntries) {
            if (!isRegistrationRegistered(reg)) {
                trackedRegistrations.remove(reg)
                continue
            }
            if (isInProcessSystemServerRegistration(reg)) {
                trackedRegistrations.remove(reg)
                continue
            }
            val callerPkg = extractPackageNameFromRegistration(reg, cfg)
            if (!cfg.isTarget(callerPkg)) continue
            extractOuterLpm(reg)?.let { lpm ->
                seenLpms.add(lpm)
                targetLpms[lpm] = java.lang.Boolean.TRUE
            }
        }

        for (lpm in targetLpms.keys) {
            pushFixesForLpm(lpm = lpm, cfg = cfg, fallbackCl = fallbackCl, targetSingleReg = null)
        }
    }

    /**
     * Delivers synthesized LocationResults through the framework's native
     * ListenerMultiplexer.deliverToListeners(Function) on FgThread (with real mMultiplexerLock
     * and mReentrancyGuard), or falls back strictly to a non-null real LPM lock.
     */
    private fun pushFixesForLpm(
        lpm: Any,
        cfg: HookConfigSnapshot,
        fallbackCl: ClassLoader,
        targetSingleReg: Any?
    ) {
        val providerName = extractProviderName(lpm)
        val lpmCl = lpm.javaClass.classLoader ?: fallbackCl
        val deliverMethod = findMethodInHierarchy(lpm.javaClass, "deliverToListeners", Function::class.java)

        isPushingLocation.set(true)
        try {
            if (deliverMethod != null) {
                val opFn = Function<Any?, Any?> { reg ->
                    if (reg == null) return@Function null
                    if (targetSingleReg != null && reg !== targetSingleReg) return@Function null
                    buildAcceptOperationForRegistration(
                        reg = reg,
                        lpmClassLoader = lpmCl,
                        providerName = providerName,
                        cfg = cfg
                    )
                }
                runCatching {
                    deliverMethod.invoke(lpm, opFn)
                }.onFailure { err ->
                    runCatching { Log.w(TAG, "deliverToListeners failed on ${lpm.javaClass.simpleName}: ${err.message}") }
                }
                return
            }

            // OEM ROM fallback: only execute if a real mMultiplexerLock/mLock is found,
            // performing both acceptLocationChange and executeOperation inside the same lock.
            val lockObj = resolveLpmLock(lpm) ?: return
            val regField = findFieldInHierarchy(lpm.javaClass, "mRegistrations")
            synchronized(lockObj) {
                val regs: List<Any> = if (targetSingleReg != null) {
                    listOf(targetSingleReg)
                } else if (regField != null) {
                    when (val raw = runCatching { regField.get(lpm) }.getOrNull()) {
                        is Map<*, *> -> raw.values.filterNotNull()
                        is Collection<*> -> raw.filterNotNull()
                        else -> emptyList()
                    }
                } else {
                    emptyList()
                }
                for (reg in regs) {
                    if (!isRegistrationRegistered(reg)) {
                        trackedRegistrations.remove(reg)
                        continue
                    }
                    if (!isRegistrationActive(reg)) continue
                    val op = buildAcceptOperationForRegistration(
                        reg = reg,
                        lpmClassLoader = lpmCl,
                        providerName = providerName,
                        cfg = cfg
                    ) ?: continue
                    val execMethod = findMethodInHierarchy(
                        reg.javaClass,
                        "executeOperation",
                        op.javaClass
                    ) ?: findMethodByArityFallback(reg.javaClass, "executeOperation", 1)
                    runCatching { execMethod?.invoke(reg, op) }
                }
            }
        } finally {
            isPushingLocation.remove()
        }
    }

    private fun buildAcceptOperationForRegistration(
        reg: Any,
        lpmClassLoader: ClassLoader,
        providerName: String?,
        cfg: HookConfigSnapshot
    ): Any? {
        if (reg.javaClass.simpleName == "GetCurrentLocationListenerRegistration") return null
        if (isInProcessSystemServerRegistration(reg)) return null
        recordTransportMapping(reg)

        val callerPkg = extractPackageNameFromRegistration(reg, cfg)
        if (!cfg.isTarget(callerPkg)) return null

        val tracked = synchronized(trackedRegistrations) {
            trackedRegistrations[reg] ?: TrackedRegistration(
                classLoader = lpmClassLoader,
                providerName = providerName,
                lastDeliveredMs = 0L,
                initialPushScheduled = true
            ).also { trackedRegistrations[reg] = it }
        }

        val now = SystemClock.elapsedRealtime()
        val targetCoord = cfg.resolveCoord(callerPkg)
        val needsReset = shouldResetLastDeliveredLocation(
            hasDeliveredOnce = tracked.hasDeliveredOnce,
            prevLat = tracked.lastAppliedLat,
            prevLng = tracked.lastAppliedLng,
            targetLat = targetCoord.latitude,
            targetLng = targetCoord.longitude,
            speedMps = cfg.speed
        )
        if (!needsReset && now - tracked.lastDeliveredMs < FIX_STALE_THRESHOLD_MS) {
            return null
        }

        if (needsReset) {
            resetLastDeliveredLocation(reg)
            tracked.hasDeliveredOnce = true
            tracked.lastAppliedLat = targetCoord.latitude
            tracked.lastAppliedLng = targetCoord.longitude
        }

        val spoofedResult = LocationSynthesizer.createLocationResult(
            classLoader = tracked.classLoader,
            config = cfg,
            packageName = callerPkg,
            originalResult = null,
            fallbackProvider = providerName ?: tracked.providerName
        ) ?: return null

        val acceptMethod = findMethodInHierarchy(
            reg.javaClass,
            "acceptLocationChange",
            spoofedResult.javaClass
        ) ?: findMethodByArityFallback(reg.javaClass, "acceptLocationChange", 1)
            ?: return null

        tracked.lastDeliveredMs = now
        val operation = runCatching { acceptMethod.invoke(reg, spoofedResult) }.getOrNull()
        if (operation != null) {
            tracked.hasDeliveredOnce = true
            tracked.lastAppliedLat = targetCoord.latitude
            tracked.lastAppliedLng = targetCoord.longitude
        }
        return operation
    }

    private fun resetLastDeliveredLocation(registration: Any) {
        runCatching {
            val setter = findMethodInHierarchy(
                registration.javaClass,
                "setLastDeliveredLocation",
                Location::class.java
            ) ?: findMethodByArityFallback(registration.javaClass, "setLastDeliveredLocation", 1)
            if (setter != null) {
                setter.invoke(registration, null)
                return
            }
            val field = findFieldInHierarchy(registration.javaClass, "mLastLocation")
            field?.set(registration, null)
        }
    }

    private fun isRegistrationRegistered(registration: Any): Boolean {
        val isRegMethod = findMethodInHierarchy(registration.javaClass, "isRegistered") ?: return true
        return runCatching { isRegMethod.invoke(registration) as? Boolean }.getOrNull() != false
    }

    private fun isRegistrationActive(registration: Any): Boolean {
        val isActMethod = findMethodInHierarchy(registration.javaClass, "isActive") ?: return true
        return runCatching { isActMethod.invoke(registration) as? Boolean }.getOrNull() != false
    }

    private fun recordTransportMapping(registration: Any) {
        runCatching {
            val getListener = findMethodInHierarchy(registration.javaClass, "getListener") ?: return
            val transport = getListener.invoke(registration) ?: return
            transportToReg[transport] = WeakReference(registration)
        }
    }

    private fun trackRegistrationAndMaybeScheduleFirstFix(
        registration: Any,
        classLoader: ClassLoader,
        providerName: String?,
        configState: HookConfigState
    ) {
        recordTransportMapping(registration)
        if (registration.javaClass.simpleName == "GetCurrentLocationListenerRegistration") {
            return
        }
        if (isInProcessSystemServerRegistration(registration)) {
            return
        }

        val tracked = synchronized(trackedRegistrations) {
            trackedRegistrations[registration] ?: TrackedRegistration(
                classLoader = classLoader,
                providerName = providerName,
                lastDeliveredMs = 0L
            ).also { trackedRegistrations[registration] = it }
        }

        val cfg = configState.snapshot
        val callerPkg = extractPackageNameFromRegistration(registration, cfg)
        if (cfg.enabled && cfg.isTarget(callerPkg) && !tracked.initialPushScheduled) {
            tracked.initialPushScheduled = true
            val regRef = WeakReference(registration)
            val targetHandler = resolveFgHandler(classLoader) ?: pusherHandler
            targetHandler?.postDelayed({
                try {
                    if (isShutDown) return@postDelayed
                    val regObj = regRef.get() ?: return@postDelayed
                    val latestCfg = configState.snapshot
                    val latestPkg = extractPackageNameFromRegistration(regObj, latestCfg)
                    if (!latestCfg.enabled || !latestCfg.isTarget(latestPkg)) return@postDelayed
                    if (isInProcessSystemServerRegistration(regObj)) return@postDelayed
                    if (!isRegistrationRegistered(regObj)) {
                        trackedRegistrations.remove(regObj)
                        return@postDelayed
                    }
                    val outerLpm = extractOuterLpm(regObj) ?: return@postDelayed
                    pushFixesForLpm(
                        lpm = outerLpm,
                        cfg = latestCfg,
                        fallbackCl = classLoader,
                        targetSingleReg = regObj
                    )
                } catch (t: Throwable) {
                    runCatching { Log.e(TAG, "Initial fix push failed", t) }
                }
            }, INITIAL_PUSH_DELAY_MS)
        }
    }

    private fun collectLocationProviderManagerHooks(
        classLoader: ClassLoader,
        configState: HookConfigState,
        specs: MutableList<HookSpec>,
        metrics: SubsystemMetrics,
        logger: (Int, String, String) -> Unit
    ) {
        val lpmClass = loadClassOrNull(
            classLoader,
            "com.android.server.location.provider.LocationProviderManager"
        )
        if (lpmClass == null) {
            metrics.skipped++
            logger(Log.WARN, TAG, "LocationProviderManager class not found")
            return
        }

        // 0. LocationProviderManager constructors -> capture every live LPM instance
        val ctors = safeDeclaredConstructors(lpmClass)
        if (ctors.isEmpty()) metrics.skipped++
        ctors.forEach { ctor ->
            specs.add(HookSpec(hookIdFor(ctor), ctor, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                chain.thisObject?.let { seenLpms.add(it) }
                result
            }))
            metrics.installed++
        }

        // 1. LocationProviderManager.getLastLocation(...)
        val getLastMethods = safeDeclaredMethods(lpmClass)
            .filter {
                it.name == "getLastLocation" &&
                    !Modifier.isAbstract(it.modifiers) &&
                    HookReturnGuards.isLocationReturnType(it.returnType)
            }
        if (getLastMethods.isEmpty()) metrics.skipped++
        getLastMethods.forEach { method ->
            specs.add(HookSpec(hookIdFor(method), method, XposedInterface.Hooker { chain ->
                chain.thisObject?.let { seenLpms.add(it) }
                val cfg = configState.snapshot
                if (!cfg.enabled) return@Hooker chain.proceed()

                val callerPkg = extractPackageNameFromArgs(chain.thisObject, chain.args, cfg)
                if (cfg.isTarget(callerPkg)) {
                    val providerName = extractProviderName(chain.thisObject)
                    val spoofed = LocationSynthesizer.createLocation(cfg, callerPkg, providerName)
                    logInterceptHit(logger, callerPkg, "LPM.getLastLocation", spoofed.provider, spoofed.latitude, spoofed.longitude)
                    return@Hooker spoofed
                }
                chain.proceed()
            }))
            metrics.installed++
        }

        // 2. LocationProviderManager.getCurrentLocation(...)
        val getCurrentMethods = safeDeclaredMethods(lpmClass)
            .filter { it.name == "getCurrentLocation" && !Modifier.isAbstract(it.modifiers) }
        if (getCurrentMethods.isEmpty()) metrics.skipped++
        getCurrentMethods.forEach { method ->
            specs.add(HookSpec(hookIdFor(method), method, XposedInterface.Hooker { chain ->
                chain.thisObject?.let { seenLpms.add(it) }
                val cfg = configState.snapshot
                if (!cfg.enabled) return@Hooker chain.proceed()

                val callerPkg = extractPackageNameFromArgs(chain.thisObject, chain.args, cfg)
                if (cfg.isTarget(callerPkg)) {
                    val providerName = extractProviderName(chain.thisObject)
                    val res = tryHandleGetCurrentLocation(
                        classLoader = classLoader,
                        returnType = method.returnType,
                        args = chain.args,
                        cfg = cfg,
                        callerPkg = callerPkg,
                        providerName = providerName,
                        methodLabel = "LPM.getCurrentLocation",
                        logger = logger
                    )
                    if (res.handled) {
                        return@Hooker res.value
                    }
                }
                chain.proceed()
            }))
            metrics.installed++
        }

        // 3. LocationProviderManager.onReportLocation(LocationResult)
        val onReportMethods = safeDeclaredMethods(lpmClass)
            .filter { it.name == "onReportLocation" && !Modifier.isAbstract(it.modifiers) }
        if (onReportMethods.isEmpty()) metrics.skipped++
        onReportMethods.forEach { method ->
            specs.add(HookSpec(hookIdFor(method), method, XposedInterface.Hooker { chain ->
                val lpm = chain.thisObject
                if (lpm != null) {
                    seenLpms.add(lpm)
                }
                val cfg = configState.snapshot
                if (lpm != null && cfg.enabled && cfg.spoofSystemNlp && cfg.targetPackages.isNotEmpty()) {
                    val activeRegs = extractRegistrationsFromLpm(lpm).filter { isRegistrationActive(it) }
                    val hasInProcessReg = activeRegs.any { isInProcessSystemServerRegistration(it) }
                    val activePkgs = activeRegs.map { extractPackageNameFromRegistration(it, cfg) }
                    val hasNonTargetActive = activePkgs.any { !cfg.isTarget(it) }
                    if (activeRegs.isNotEmpty() && !hasInProcessReg && !hasNonTargetActive) {
                        val distinctTargetPkgs = activePkgs.filterNotNull().distinct()
                        val overridePkg = if (distinctTargetPkgs.size == 1) distinctTargetPkgs[0] else null
                        val providerName = extractProviderName(lpm)
                        val args = chain.args.toTypedArray()
                        var replaced = false
                        for (i in args.indices) {
                            val arg = args[i] ?: continue
                            if (arg.javaClass.name == "android.location.LocationResult") {
                                val spoofed = LocationSynthesizer.createLocationResult(
                                    classLoader = classLoader,
                                    config = cfg,
                                    packageName = overridePkg,
                                    originalResult = arg,
                                    fallbackProvider = providerName
                                )
                                if (spoofed != null) {
                                    args[i] = spoofed
                                    replaced = true
                                }
                            } else if (arg is Location) {
                                args[i] = LocationSynthesizer.createLocation(cfg, overridePkg, arg.provider ?: providerName, arg)
                                replaced = true
                            }
                        }
                        if (replaced) {
                            val coord = cfg.resolveCoord(overridePkg)
                            logInterceptHit(
                                logger,
                                overridePkg ?: "system_nlp_all",
                                "LPM.onReportLocation",
                                providerName,
                                coord.latitude,
                                coord.longitude
                            )
                            return@Hooker chain.proceed(args)
                        }
                    }
                }
                chain.proceed()
            }))
            metrics.installed++
        }

        // 4. ListenerMultiplexer.putRegistration fallback -> captures all LPM registrations even if OEM subclasses don't override onRegister()
        val multiplexerClass = loadClassOrNull(
            classLoader,
            "com.android.server.location.listeners.ListenerMultiplexer"
        )
        val regBaseClass = loadClassOrNull(
            classLoader,
            "com.android.server.location.provider.LocationProviderManager\$Registration"
        )
        if (multiplexerClass != null) {
            val putMethods = safeDeclaredMethods(multiplexerClass)
                .filter { !Modifier.isAbstract(it.modifiers) && it.name == "putRegistration" }
            if (putMethods.isEmpty()) metrics.skipped++
            putMethods.forEach { method ->
                specs.add(HookSpec(hookIdFor(method), method, XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val thisObj = chain.thisObject ?: return@Hooker result
                    if (!lpmClass.isInstance(thisObj)) return@Hooker result
                    seenLpms.add(thisObj)
                    val reg = findRegistrationArg(chain.args, regBaseClass) ?: return@Hooker result
                    val providerName = extractProviderName(thisObj)
                    trackRegistrationAndMaybeScheduleFirstFix(reg, classLoader, providerName, configState)
                    result
                }))
                metrics.installed++
            }
        } else {
            metrics.skipped++
        }

        // 5. LocationProviderManager$Registration and subclasses
        val regClassNames = listOf(
            "com.android.server.location.provider.LocationProviderManager\$Registration",
            "com.android.server.location.provider.LocationProviderManager\$LocationRegistration",
            "com.android.server.location.provider.LocationProviderManager\$LocationListenerRegistration",
            "com.android.server.location.provider.LocationProviderManager\$LocationPendingIntentRegistration",
            "com.android.server.location.provider.LocationProviderManager\$GetCurrentLocationListenerRegistration"
        )

        val hookedMethods = HashSet<Method>()
        for (clsName in regClassNames) {
            val regClass = loadClassOrNull(classLoader, clsName)
            if (regClass == null) {
                metrics.skipped++
                continue
            }

            // 5a. Delivery hooks
            val regDeclaredMethods = safeDeclaredMethods(regClass)
            val deliveryCandidates = regDeclaredMethods.filter { m ->
                !Modifier.isAbstract(m.modifiers) &&
                    (m.name == "acceptLocationChange" || m.name == "deliverLocation" || m.name == "onLocationChanged")
            }
            deliveryCandidates.forEach { method ->
                if (!hookedMethods.add(method)) return@forEach
                specs.add(HookSpec(hookIdFor(method), method, XposedInterface.Hooker { chain ->
                    val registration = chain.thisObject
                    if (registration != null) {
                        extractOuterLpm(registration)?.let { seenLpms.add(it) }
                        recordTransportMapping(registration)
                        trackedRegistrations[registration]?.lastDeliveredMs = SystemClock.elapsedRealtime()
                    }
                    if (isPushingLocation.get() == true) {
                        return@Hooker chain.proceed()
                    }
                    if (isInProcessSystemServerRegistration(registration)) {
                        return@Hooker chain.proceed()
                    }

                    val cfg = configState.snapshot
                    if (!cfg.enabled) {
                        if (registration != null) {
                            trackedRegistrations[registration]?.hasDeliveredOnce = false
                        }
                        return@Hooker chain.proceed()
                    }

                    val callerPkg = extractPackageNameFromRegistration(registration, cfg)
                    if (!cfg.isTarget(callerPkg)) {
                        if (registration != null) {
                            trackedRegistrations[registration]?.hasDeliveredOnce = false
                        }
                        return@Hooker chain.proceed()
                    }

                    val args = chain.args.toTypedArray()
                    var replaced = false
                    var providerForLog: String? = null
                    for (i in args.indices) {
                        val arg = args[i] ?: continue
                        val argClassName = arg.javaClass.name
                        if (argClassName == "android.location.LocationResult") {
                            val spoofedResult = LocationSynthesizer.createLocationResult(
                                classLoader, cfg, callerPkg, arg
                            )
                            if (spoofedResult != null) {
                                args[i] = spoofedResult
                                replaced = true
                            }
                        } else if (arg is Location) {
                            providerForLog = arg.provider
                            args[i] = LocationSynthesizer.createLocation(cfg, callerPkg, arg.provider, arg)
                            replaced = true
                        }
                    }
                    if (replaced) {
                        val coord = cfg.resolveCoord(callerPkg)
                        if (registration != null) {
                            trackedRegistrations[registration]?.let { tr ->
                                tr.lastDeliveredMs = SystemClock.elapsedRealtime()
                                tr.hasDeliveredOnce = true
                                tr.lastAppliedLat = coord.latitude
                                tr.lastAppliedLng = coord.longitude
                            }
                        }
                        logInterceptHit(
                            logger,
                            callerPkg,
                            "Reg.${method.name}",
                            providerForLog ?: extractProviderName(extractOuterLpm(registration)),
                            coord.latitude,
                            coord.longitude
                        )
                        chain.proceed(args)
                    } else {
                        chain.proceed()
                    }
                }))
                metrics.installed++
            }

            // 5b. Lifecycle hooks (onRegister / onUnregister)
            val lifecycleCandidates = regDeclaredMethods.filter { m ->
                !Modifier.isAbstract(m.modifiers) && (m.name == "onRegister" || m.name == "onUnregister")
            }
            lifecycleCandidates.forEach { method ->
                if (!hookedMethods.add(method)) return@forEach
                if (method.name == "onRegister") {
                    specs.add(HookSpec(hookIdFor(method), method, XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        val registration = chain.thisObject ?: return@Hooker result
                        val outerLpm = extractOuterLpm(registration)
                        if (outerLpm != null) {
                            seenLpms.add(outerLpm)
                        }
                        val providerName = extractProviderName(outerLpm)
                        trackRegistrationAndMaybeScheduleFirstFix(registration, classLoader, providerName, configState)
                        result
                    }))
                } else {
                    specs.add(HookSpec(hookIdFor(method), method, XposedInterface.Hooker { chain ->
                        chain.thisObject?.let { reg ->
                            trackedRegistrations.remove(reg)
                        }
                        chain.proceed()
                    }))
                }
                metrics.installed++
            }
        }

        // 6. LocationTransport.deliverOnLocationChanged (final outbound gate before leaving system_server)
        val transportClassNames = listOf(
            "com.android.server.location.provider.LocationProviderManager\$LocationListenerTransport",
            "com.android.server.location.provider.LocationProviderManager\$LocationPendingIntentTransport",
            "com.android.server.location.provider.LocationProviderManager\$GetCurrentLocationTransport"
        )
        for (clsName in transportClassNames) {
            val transportClass = loadClassOrNull(classLoader, clsName)
            if (transportClass == null) {
                metrics.skipped++
                continue
            }
            val deliverMethods = safeDeclaredMethods(transportClass)
                .filter { !Modifier.isAbstract(it.modifiers) && it.name == "deliverOnLocationChanged" }
            if (deliverMethods.isEmpty()) metrics.skipped++
            deliverMethods.forEach { method ->
                if (!hookedMethods.add(method)) return@forEach
                specs.add(HookSpec(hookIdFor(method), method, XposedInterface.Hooker { chain ->
                    if (isPushingLocation.get() == true) {
                        return@Hooker chain.proceed()
                    }
                    val cfg = configState.snapshot
                    if (!cfg.enabled) return@Hooker chain.proceed()

                    val transport = chain.thisObject ?: return@Hooker chain.proceed()
                    val reg = transportToReg[transport]?.get() ?: return@Hooker chain.proceed()
                    if (isInProcessSystemServerRegistration(reg)) return@Hooker chain.proceed()
                    val callerPkg = extractPackageNameFromRegistration(reg, cfg)
                    if (!cfg.isTarget(callerPkg)) return@Hooker chain.proceed()

                    trackedRegistrations[reg]?.lastDeliveredMs = SystemClock.elapsedRealtime()
                    val providerName = extractProviderName(extractOuterLpm(reg))
                    val args = chain.args.toTypedArray()
                    var replaced = false
                    for (i in args.indices) {
                        val arg = args[i] ?: continue
                        if (arg.javaClass.name == "android.location.LocationResult") {
                            val spoofed = LocationSynthesizer.createLocationResult(
                                classLoader = classLoader,
                                config = cfg,
                                packageName = callerPkg,
                                originalResult = arg,
                                fallbackProvider = providerName
                            )
                            if (spoofed != null) {
                                args[i] = spoofed
                                replaced = true
                            }
                        } else if (arg is Location) {
                            args[i] = LocationSynthesizer.createLocation(cfg, callerPkg, arg.provider ?: providerName, arg)
                            replaced = true
                        }
                    }
                    if (replaced) {
                        val coord = cfg.resolveCoord(callerPkg)
                        trackedRegistrations[reg]?.let { tr ->
                            tr.lastDeliveredMs = SystemClock.elapsedRealtime()
                            tr.hasDeliveredOnce = true
                            tr.lastAppliedLat = coord.latitude
                            tr.lastAppliedLng = coord.longitude
                        }
                        logInterceptHit(
                            logger,
                            callerPkg,
                            "Transport.deliverOnLocationChanged",
                            providerName,
                            coord.latitude,
                            coord.longitude
                        )
                        chain.proceed(args)
                    } else {
                        chain.proceed()
                    }
                }))
                metrics.installed++
            }
        }
    }

    private fun findRegistrationArg(args: List<Any?>, regBaseClass: Class<*>?): Any? {
        for (arg in args) {
            if (arg == null) continue
            if (regBaseClass != null && regBaseClass.isInstance(arg)) return arg
            if (findMethodInHierarchy(arg.javaClass, "getIdentity") != null &&
                findMethodInHierarchy(arg.javaClass, "getListener") != null
            ) {
                return arg
            }
        }
        return null
    }

    private fun tryHandleGetCurrentLocation(
        classLoader: ClassLoader,
        returnType: Class<*>,
        args: List<Any?>,
        cfg: HookConfigSnapshot,
        callerPkg: String?,
        providerName: String?,
        methodLabel: String,
        logger: (Int, String, String) -> Unit
    ): ShortCircuitResult {
        if (!HookReturnGuards.isGetCurrentLocationSupportedReturnType(returnType)) {
            return ShortCircuitResult(handled = false, value = null)
        }
        val handler = resolveFgHandler(classLoader) ?: pusherHandler
            ?: return ShortCircuitResult(handled = false, value = null)
        val (callbackObj, onLocationMethod) = findLocationCallback(args)
            ?: return ShortCircuitResult(handled = false, value = null)
        val retGuard = HookReturnGuards.resolveGetCurrentLocationReturn(returnType) {
            createCancellationSignalTransport()
        }
        if (!retGuard.handled) {
            return retGuard
        }
        val spoofedLocation = LocationSynthesizer.createLocation(cfg, callerPkg, providerName)
        logInterceptHit(
            logger,
            callerPkg,
            methodLabel,
            spoofedLocation.provider,
            spoofedLocation.latitude,
            spoofedLocation.longitude
        )
        handler.post {
            try {
                onLocationMethod.invoke(callbackObj, spoofedLocation)
            } catch (t: Throwable) {
                runCatching {
                    logger(Log.WARN, TAG, "$methodLabel async callback.onLocation failed for $callerPkg: ${t.message}")
                }
            }
        }
        return retGuard
    }

    private fun findLocationCallback(args: List<Any?>): Pair<Any, Method>? {
        for (arg in args) {
            if (arg == null) continue
            val m = findMethodInHierarchy(arg.javaClass, "onLocation", Location::class.java)
                ?: safeMethods(arg.javaClass).firstOrNull { candidate ->
                    candidate.name == "onLocation" &&
                        candidate.parameterCount == 1 &&
                        candidate.parameterTypes[0] == Location::class.java
                }
            if (m != null) {
                runCatching { m.isAccessible = true }
                return arg to m
            }
        }
        return null
    }

    private fun createCancellationSignalTransport(): Any? {
        return runCatching {
            val csClass = Class.forName("android.os.CancellationSignal")
            val createTransport = csClass.getMethod("createTransport")
            createTransport.invoke(null)
        }.getOrNull()
    }

    private fun collectLocationManagerServiceHooks(
        classLoader: ClassLoader,
        configState: HookConfigState,
        specs: MutableList<HookSpec>,
        metrics: SubsystemMetrics,
        logger: (Int, String, String) -> Unit
    ) {
        val lmsClass = loadClassOrNull(classLoader, "com.android.server.location.LocationManagerService")
        if (lmsClass == null) {
            metrics.skipped++
            logger(Log.WARN, TAG, "LocationManagerService class not found")
            return
        }

        val lmsDeclaredMethods = safeDeclaredMethods(lmsClass)
        val getLastMethods = lmsDeclaredMethods
            .filter {
                it.name == "getLastLocation" &&
                    !Modifier.isAbstract(it.modifiers) &&
                    HookReturnGuards.isLocationReturnType(it.returnType)
            }
        if (getLastMethods.isEmpty()) metrics.skipped++
        getLastMethods.forEach { method ->
            val knownPkgIdx = resolveKnownPackageParamIndex(method, skipFirstStringIfProvider = true)
            specs.add(HookSpec(hookIdFor(method), method, XposedInterface.Hooker { chain ->
                val cfg = configState.snapshot
                if (!cfg.enabled) return@Hooker chain.proceed()

                val callerPkg = extractPackageNameFromArgs(chain.thisObject, chain.args, cfg, knownPkgIdx)
                if (cfg.isTarget(callerPkg)) {
                    val providerArg = chain.args.firstOrNull { it is String && it in KNOWN_PROVIDERS } as? String
                    val spoofed = LocationSynthesizer.createLocation(cfg, callerPkg, providerArg)
                    logInterceptHit(logger, callerPkg, "LMS.getLastLocation", spoofed.provider, spoofed.latitude, spoofed.longitude)
                    return@Hooker spoofed
                }
                chain.proceed()
            }))
            metrics.installed++
        }

        val getCurrentMethods = lmsDeclaredMethods
            .filter { it.name == "getCurrentLocation" && !Modifier.isAbstract(it.modifiers) }
        if (getCurrentMethods.isEmpty()) metrics.skipped++
        getCurrentMethods.forEach { method ->
            val knownPkgIdx = resolveKnownPackageParamIndex(method, skipFirstStringIfProvider = true)
            specs.add(HookSpec(hookIdFor(method), method, XposedInterface.Hooker { chain ->
                val cfg = configState.snapshot
                if (!cfg.enabled) return@Hooker chain.proceed()

                val callerPkg = extractPackageNameFromArgs(chain.thisObject, chain.args, cfg, knownPkgIdx)
                if (cfg.isTarget(callerPkg)) {
                    val providerArg = chain.args.firstOrNull { it is String && it in KNOWN_PROVIDERS } as? String
                    val res = tryHandleGetCurrentLocation(
                        classLoader = classLoader,
                        returnType = method.returnType,
                        args = chain.args,
                        cfg = cfg,
                        callerPkg = callerPkg,
                        providerName = providerArg,
                        methodLabel = "LMS.getCurrentLocation",
                        logger = logger
                    )
                    if (res.handled) {
                        return@Hooker res.value
                    }
                }
                chain.proceed()
            }))
            metrics.installed++
        }
    }

    private fun collectGnssHooks(
        classLoader: ClassLoader,
        configState: HookConfigState,
        specs: MutableList<HookSpec>,
        metrics: SubsystemMetrics,
        logger: (Int, String, String) -> Unit
    ) {
        val hookedMethods = HashSet<Method>()

        val gnssProviderClasses = listOf(
            "com.android.server.location.gnss.GnssNmeaProvider",
            "com.android.server.location.gnss.GnssStatusProvider",
            "com.android.server.location.gnss.GnssMeasurementsProvider"
        )

        for (clsName in gnssProviderClasses) {
            val providerClass = loadClassOrNull(classLoader, clsName)
            if (providerClass == null) {
                metrics.skipped++
                continue
            }
            val addListeners = safeDeclaredMethods(providerClass)
                .filter { !Modifier.isAbstract(it.modifiers) && it.name == "addListener" }
            if (addListeners.isEmpty()) metrics.skipped++
            addListeners.forEach { method ->
                if (!hookedMethods.add(method)) return@forEach
                val knownPkgIdx = resolveKnownPackageParamIndex(method, skipFirstStringIfProvider = false)
                specs.add(HookSpec(hookIdFor(method), method, XposedInterface.Hooker { chain ->
                    val cfg = configState.snapshot
                    if (!cfg.enabled || !cfg.blockNmea) return@Hooker chain.proceed()

                    val callerPkg = extractPackageNameFromArgs(chain.thisObject, chain.args, cfg, knownPkgIdx)
                    if (cfg.isTarget(callerPkg)) {
                        val retGuard = HookReturnGuards.resolveSuccessSuppressValue(method.returnType)
                        if (retGuard.handled) {
                            return@Hooker retGuard.value
                        }
                    }
                    chain.proceed()
                }))
                metrics.installed++
            }
        }

        val multiplexerClasses = gnssProviderClasses + listOf(
            "com.android.server.location.gnss.GnssListenerMultiplexer",
            "com.android.server.location.listeners.ListenerMultiplexer"
        )
        for (clsName in multiplexerClasses) {
            val clazz = loadClassOrNull(classLoader, clsName)
            if (clazz == null) {
                metrics.skipped++
                continue
            }
            safeDeclaredMethods(clazz)
                .filter { !Modifier.isAbstract(it.modifiers) && it.name == "deliverToListeners" }
                .forEach { method ->
                    if (!hookedMethods.add(method)) return@forEach
                    specs.add(HookSpec(hookIdFor(method), method, XposedInterface.Hooker { chain ->
                        if (isPushingLocation.get() == true) {
                            return@Hooker chain.proceed()
                        }
                        val targetObj = chain.thisObject
                        val targetClassName = targetObj?.javaClass?.name ?: return@Hooker chain.proceed()
                        val isFilteredGnssProvider = targetClassName.contains("GnssNmeaProvider") ||
                            targetClassName.contains("GnssStatusProvider") ||
                            targetClassName.contains("GnssMeasurementsProvider")
                        if (!isFilteredGnssProvider) {
                            return@Hooker chain.proceed()
                        }
                        val cfg = configState.snapshot
                        if (!cfg.enabled || !cfg.blockNmea || cfg.targetPackages.isEmpty()) {
                            return@Hooker chain.proceed()
                        }

                        val args = chain.args.toTypedArray()
                        var wrapped = false
                        for (i in args.indices) {
                            val arg = args[i]
                            if (arg is Function<*, *>) {
                                @Suppress("UNCHECKED_CAST")
                                val origFn = arg as Function<Any?, Any?>
                                args[i] = Function<Any?, Any?> { reg ->
                                    val regPkg = extractPackageNameFromRegistration(reg, cfg)
                                    if (cfg.isTarget(regPkg)) {
                                        null
                                    } else {
                                        origFn.apply(reg)
                                    }
                                }
                                wrapped = true
                            }
                        }
                        if (wrapped) chain.proceed(args) else chain.proceed()
                    }))
                    metrics.installed++
                }
        }
    }

    private fun collectTelephonyRegistryHooks(
        classLoader: ClassLoader,
        configState: HookConfigState,
        specs: MutableList<HookSpec>,
        metrics: SubsystemMetrics,
        logger: (Int, String, String) -> Unit
    ) {
        val trClass = loadClassOrNull(classLoader, "com.android.server.TelephonyRegistry")
        if (trClass == null) {
            metrics.skipped++
            logger(Log.WARN, TAG, "TelephonyRegistry class not found")
            return
        }
        val accessCheckNames = setOf(
            "checkFineLocationAccess",
            "checkCoarseLocationAccess"
        )
        val methods = safeDeclaredMethods(trClass)
            .filter { !Modifier.isAbstract(it.modifiers) && it.name in accessCheckNames }
        if (methods.isEmpty()) metrics.skipped++
        methods.forEach { method ->
            val knownPkgIdx = resolveKnownPackageParamIndex(method, skipFirstStringIfProvider = false)
            specs.add(HookSpec(hookIdFor(method), method, XposedInterface.Hooker { chain ->
                val cfg = configState.snapshot
                if (!cfg.enabled || !cfg.blockCellInfo || cfg.targetPackages.isEmpty()) {
                    return@Hooker chain.proceed()
                }
                val callerPkg = extractPackageFromTelephonyArgs(chain.thisObject, chain.args, cfg, knownPkgIdx)
                if (cfg.isTarget(callerPkg)) {
                    val retGuard = HookReturnGuards.resolveBooleanDenyValue(method.returnType)
                    if (retGuard.handled) {
                        return@Hooker retGuard.value
                    }
                }
                chain.proceed()
            }))
            metrics.installed++
        }
    }

    private fun collectWifiServiceHooks(
        classLoader: ClassLoader,
        configState: HookConfigState,
        specs: MutableList<HookSpec>,
        metrics: SubsystemMetrics,
        dynamicInstaller: ((List<HookSpec>) -> Unit)?,
        logger: (Int, String, String) -> Unit
    ) {
        val seenWifiMethods = HashSet<Method>()

        // 1. Direct lookup on system_server classLoader
        collectWifiSpecsFromClassLoader(classLoader, configState, specs, metrics, seenWifiMethods, logger)

        // 2. Already-running / hot-reload fallback via ServiceManager.getService("wifi")
        val runningWifiService = fetchRunningWifiService()
        if (runningWifiService != null) {
            val runningClass = runningWifiService.javaClass
            val runningCl = runningClass.classLoader
            if (runningClass.name.contains("WifiService")) {
                collectWifiSpecsForClass(runningClass, configState, specs, metrics, seenWifiMethods, logger)
            }
            if (runningCl != null && runningCl !== classLoader) {
                collectWifiSpecsFromClassLoader(runningCl, configState, specs, metrics, seenWifiMethods, logger)
            }
        }

        // 3. Dynamic Android 11-17 APEX ClassLoader hook via SystemServiceManager
        if (dynamicInstaller != null) {
            val ssmClass = loadClassOrNull(classLoader, "com.android.server.SystemServiceManager")
            if (ssmClass != null) {
                val startMethods = safeDeclaredMethods(ssmClass).filter { m ->
                    !Modifier.isAbstract(m.modifiers) && (
                        (m.name == "startServiceFromJar" && m.parameterCount == 2 &&
                            m.parameterTypes[0] == String::class.java && m.parameterTypes[1] == String::class.java) ||
                            (m.name == "startService" && m.parameterCount == 1 && m.parameterTypes[0] == Class::class.java)
                        )
                }
                startMethods.forEach { method ->
                    specs.add(HookSpec(hookIdFor(method), method, XposedInterface.Hooker { chain ->
                        val arg0 = chain.args.firstOrNull()
                        val serviceName = when (arg0) {
                            is String -> arg0
                            is Class<*> -> arg0.name
                            else -> null
                        }
                        val result = chain.proceed()
                        if (serviceName != null && serviceName.contains("WifiService")) {
                            val candidateLoaders = LinkedHashSet<ClassLoader>()
                            result?.javaClass?.classLoader?.let { candidateLoaders.add(it) }
                            val svc = fetchRunningWifiService()
                            svc?.javaClass?.classLoader?.let { candidateLoaders.add(it) }

                            val dynamicSpecs = mutableListOf<HookSpec>()
                            val dynMetrics = SubsystemMetrics()
                            val dynSeen = HashSet<Method>()

                            if (svc != null && svc.javaClass.name.contains("WifiService")) {
                                val cl = svc.javaClass.classLoader
                                if (cl == null || hookedWifiClassLoaders.add(cl)) {
                                    collectWifiSpecsForClass(svc.javaClass, configState, dynamicSpecs, dynMetrics, dynSeen, logger)
                                    if (cl != null) {
                                        collectWifiSpecsFromClassLoader(cl, configState, dynamicSpecs, dynMetrics, dynSeen, logger)
                                    }
                                }
                            }
                            for (cl in candidateLoaders) {
                                if (hookedWifiClassLoaders.add(cl)) {
                                    collectWifiSpecsFromClassLoader(cl, configState, dynamicSpecs, dynMetrics, dynSeen, logger)
                                }
                            }
                            if (dynamicSpecs.isNotEmpty()) {
                                logger(
                                    Log.INFO,
                                    TAG,
                                    "Dynamic APEX WifiService hook triggered via ${method.name}($serviceName): installing ${dynamicSpecs.size} hooks"
                                )
                                dynamicInstaller(dynamicSpecs)
                            }
                        }
                        result
                    }))
                    metrics.installed++
                }
            } else {
                metrics.skipped++
            }
        }
    }

    private fun fetchRunningWifiService(): Any? {
        return runCatching {
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            getService.invoke(null, "wifi")
        }.getOrNull()
    }

    private fun collectWifiSpecsFromClassLoader(
        classLoader: ClassLoader,
        configState: HookConfigState,
        specs: MutableList<HookSpec>,
        metrics: SubsystemMetrics,
        seenMethods: MutableSet<Method>,
        logger: (Int, String, String) -> Unit
    ) {
        val wifiClasses = listOf(
            "com.android.server.wifi.WifiServiceImpl",
            "com.android.server.wifi.BaseWifiService"
        )
        var foundAny = false
        for (clsName in wifiClasses) {
            val wifiClass = loadClassOrNull(classLoader, clsName)
            if (wifiClass == null) {
                metrics.skipped++
                continue
            }
            foundAny = true
            collectWifiSpecsForClass(wifiClass, configState, specs, metrics, seenMethods, logger)
        }
        if (foundAny) {
            hookedWifiClassLoaders.add(classLoader)
        }
    }

    private fun collectWifiSpecsForClass(
        wifiClass: Class<*>,
        configState: HookConfigState,
        specs: MutableList<HookSpec>,
        metrics: SubsystemMetrics,
        seenMethods: MutableSet<Method>,
        logger: (Int, String, String) -> Unit
    ) {
        val wifiDeclaredMethods = safeDeclaredMethods(wifiClass)
        val scanMethods = wifiDeclaredMethods
            .filter { !Modifier.isAbstract(it.modifiers) && it.name == "getScanResults" }
        if (scanMethods.isEmpty()) metrics.skipped++
        scanMethods.forEach { method ->
            if (!seenMethods.add(method)) return@forEach
            val knownPkgIdx = resolveKnownPackageParamIndex(method, skipFirstStringIfProvider = false)
            specs.add(HookSpec(hookIdFor(method), method, XposedInterface.Hooker { chain ->
                val cfg = configState.snapshot
                if (!cfg.enabled || !cfg.blockWifiScan) return@Hooker chain.proceed()

                val callerPkg = extractPackageNameFromArgs(chain.thisObject, chain.args, cfg, knownPkgIdx)
                if (cfg.isTarget(callerPkg)) {
                    val retGuard = HookReturnGuards.resolveEmptyListOrSlice(method.returnType)
                    if (retGuard.handled) {
                        val coord = cfg.resolveCoord(callerPkg)
                        logInterceptHit(logger, callerPkg, "Wifi.getScanResults", "wifi", coord.latitude, coord.longitude)
                        return@Hooker retGuard.value
                    }
                }
                chain.proceed()
            }))
            metrics.installed++
        }

        val connMethods = wifiDeclaredMethods
            .filter { !Modifier.isAbstract(it.modifiers) && it.name == "getConnectionInfo" }
        if (connMethods.isEmpty()) metrics.skipped++
        connMethods.forEach { method ->
            if (!seenMethods.add(method)) return@forEach
            val knownPkgIdx = resolveKnownPackageParamIndex(method, skipFirstStringIfProvider = false)
            specs.add(HookSpec(hookIdFor(method), method, XposedInterface.Hooker { chain ->
                val cfg = configState.snapshot
                if (!cfg.enabled || !cfg.blockWifiScan) return@Hooker chain.proceed()

                val callerPkg = extractPackageNameFromArgs(chain.thisObject, chain.args, cfg, knownPkgIdx)
                if (cfg.isTarget(callerPkg) && HookReturnGuards.isWifiInfoReturnType(method.returnType)) {
                    val sanitized = createSanitizedWifiInfo(wifiClass.classLoader)
                    if (sanitized != null) {
                        val coord = cfg.resolveCoord(callerPkg)
                        logInterceptHit(logger, callerPkg, "Wifi.getConnectionInfo", "wifi", coord.latitude, coord.longitude)
                        return@Hooker sanitized
                    }
                }
                chain.proceed()
            }))
            metrics.installed++
        }
    }

    private fun createSanitizedWifiInfo(classLoader: ClassLoader?): Any? {
        // Prefer WifiInfo.Builder (API 31+) to avoid mutating any shared WifiServiceImpl instance
        val fromBuilder = runCatching {
            val builderClass = Class.forName("android.net.wifi.WifiInfo\$Builder", false, classLoader ?: javaClass.classLoader)
            val builder = builderClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            runCatching {
                builderClass.getMethod("setBssid", String::class.java).invoke(builder, EMPTY_BSSID)
            }
            runCatching {
                builderClass.getMethod("setSsid", ByteArray::class.java).invoke(builder, ByteArray(0))
            }
            builderClass.getMethod("build").invoke(builder)
        }.getOrNull()
        if (fromBuilder != null) return fromBuilder

        // Fallback: default WifiInfo() constructor + reflective setters
        return runCatching {
            val wifiInfoClass = Class.forName("android.net.wifi.WifiInfo", false, classLoader ?: javaClass.classLoader)
            val ctor = wifiInfoClass.getDeclaredConstructor().apply { isAccessible = true }
            val info = ctor.newInstance()
            runCatching {
                findMethodInHierarchy(wifiInfoClass, "setBSSID", String::class.java)?.invoke(info, EMPTY_BSSID)
            }
            runCatching {
                findMethodInHierarchy(wifiInfoClass, "setMacAddress", String::class.java)?.invoke(info, EMPTY_BSSID)
            }
            runCatching {
                findMethodByArityFallback(wifiInfoClass, "setSSID", 1)?.invoke(info, null)
            }
            info
        }.getOrNull()
    }

    // --- Rate-Limited Diagnostic Logging ---

    private fun logInterceptHit(
        logger: (Int, String, String) -> Unit,
        pkg: String?,
        methodLabel: String,
        provider: String?,
        lat: Double,
        lng: Double
    ) {
        val key = "${pkg.orEmpty()}|$methodLabel"
        val now = SystemClock.elapsedRealtime()
        val prev = hitLogTimestamps[key]
        if (prev != null && now - prev < HIT_LOG_INTERVAL_MS) return
        if (hitLogTimestamps.size >= 128) hitLogTimestamps.clear()
        hitLogTimestamps[key] = now
        logger(
            Log.INFO,
            TAG,
            "Hit[$methodLabel]: pkg=$pkg, provider=${provider ?: "default"}, spoofed=(${String.format(Locale.US, "%.6f", lat)}, ${String.format(Locale.US, "%.6f", lng)})"
        )
    }

    // --- Defensive Reflection & Strict Caller Identity Helpers ---

    private val KNOWN_PROVIDERS = setOf("gps", "network", "fused", "passive")

    internal fun hookIdFor(executable: Executable): String {
        val params = executable.parameterTypes.joinToString(",") { it.name }
        val memberName = if (executable is Constructor<*>) "<init>" else executable.name
        return "aeroloc:sys:${executable.declaringClass.name}#$memberName($params)"
    }

    private fun resolveKnownPackageParamIndex(method: Method, skipFirstStringIfProvider: Boolean): Int {
        val types = method.parameterTypes
        var skippedProvider = false
        for (i in types.indices) {
            if (types[i] == String::class.java) {
                if (skipFirstStringIfProvider && i == 0 && !skippedProvider) {
                    skippedProvider = true
                    continue
                }
                return i
            }
        }
        return -1
    }

    private fun loadClassOrNull(cl: ClassLoader, name: String): Class<*>? {
        return runCatching { Class.forName(name, false, cl) }.getOrNull()
    }

    private fun extractProviderName(lpmInstance: Any?): String? {
        if (lpmInstance == null) return null
        return runCatching {
            val m = findMethodInHierarchy(lpmInstance.javaClass, "getName")
            m?.invoke(lpmInstance) as? String
        }.getOrNull()
    }

    private fun extractOuterLpm(registration: Any?): Any? {
        if (registration == null) return null
        val fromGetOwner = runCatching {
            findMethodInHierarchy(registration.javaClass, "getOwner")?.invoke(registration)
        }.getOrNull()
        if (fromGetOwner != null) return fromGetOwner
        return runCatching {
            val outerField = findFieldInHierarchy(registration.javaClass, "this$0") ?: return@runCatching null
            outerField.get(registration)
        }.getOrNull()
    }

    private fun extractPackageNameFromRegistration(registration: Any?, cfg: HookConfigSnapshot): String? {
        if (registration == null) return null
        return runCatching {
            val getIdentity = findMethodInHierarchy(registration.javaClass, "getIdentity")
            val identity = getIdentity?.invoke(registration) ?: return@runCatching null
            val pkg = extractPackageFromCallerIdentity(identity)
            if (pkg == GMS_PACKAGE) {
                val getRequest = findMethodInHierarchy(registration.javaClass, "getRequest")
                val req = getRequest?.invoke(registration)
                extractTargetFromLocationRequestWorkSource(req, cfg)?.let { return@runCatching it }
            }
            pkg
        }.getOrNull()
    }

    /**
     * Strict caller package resolution (CallerIdentity & Calling UID authoritative):
     * 1. Authoritative CallerIdentity argument (`getPackageName()`).
     * 2. Calling UID via `Binder.getCallingUid()` + `PackageManager.getPackagesForUid(uid)`.
     *    If an explicit String argument matches `uidPackages`, return that exact verified package
     *    (avoiding shared-UID false positives). Otherwise fall back to `uidPackages`.
     * 3. Only if UID < 10000 or `uidPackages` is unavailable, inspect ONLY [knownPkgArgIndex]
     *    — never scan arbitrary String arguments (which may be `attributionTag` / `featureId`).
     */
    private fun extractPackageNameFromArgs(
        serviceInstance: Any?,
        args: List<Any?>,
        cfg: HookConfigSnapshot,
        knownPkgArgIndex: Int = -1
    ): String? {
        var resolvedPkg: String? = null
        // 1. CallerIdentity argument is authoritative (never spoof in-process system_server callers)
        for (arg in args) {
            if (arg != null && arg.javaClass.name.endsWith("CallerIdentity")) {
                if (isInProcessSystemServerIdentity(arg)) {
                    return null
                }
                extractPackageFromCallerIdentity(arg)?.let {
                    resolvedPkg = it
                    break
                }
            }
        }

        // 2. Calling UID + PackageManager.getPackagesForUid(uid)
        if (resolvedPkg == null) {
            if (Binder.getCallingPid() == myPidProvider()) {
                return null
            }
            val uid = Binder.getCallingUid()
            val uidPackages = getPackagesForUid(serviceInstance, uid)
            if (!uidPackages.isNullOrEmpty()) {
                resolvedPkg = resolveVerifiedPackageFromUidPackages(args, uidPackages, cfg)
            } else if (knownPkgArgIndex in args.indices) {
                val candidate = args[knownPkgArgIndex] as? String
                if (!candidate.isNullOrEmpty() && candidate !in KNOWN_PROVIDERS) {
                    resolvedPkg = candidate
                }
            }
        }

        // 3. GMS FusedLocationProvider WorkSource unwrapping
        if (resolvedPkg == GMS_PACKAGE) {
            for (arg in args) {
                if (arg != null && arg.javaClass.name.endsWith("LocationRequest")) {
                    extractTargetFromLocationRequestWorkSource(arg, cfg)?.let { return it }
                }
            }
        }
        return resolvedPkg
    }

    private fun extractTargetFromLocationRequestWorkSource(locationRequest: Any?, cfg: HookConfigSnapshot): String? {
        if (locationRequest == null) return null
        return runCatching {
            val getWs = findMethodInHierarchy(locationRequest.javaClass, "getWorkSource")
            val ws = getWs?.invoke(locationRequest) ?: return@runCatching null
            val sizeMethod = findMethodInHierarchy(ws.javaClass, "size") ?: return@runCatching null
            val getPkgMethod = findMethodInHierarchy(ws.javaClass, "getPackageName", Int::class.javaPrimitiveType!!)
                ?: findMethodInHierarchy(ws.javaClass, "getName", Int::class.javaPrimitiveType!!)
                ?: return@runCatching null
            val count = (sizeMethod.invoke(ws) as? Int) ?: 0
            for (i in 0 until count) {
                val wsPkg = getPkgMethod.invoke(ws, i) as? String
                if (cfg.isTarget(wsPkg)) return@runCatching wsPkg
            }
            null
        }.getOrNull()
    }

    private fun extractPackageFromTelephonyArgs(
        registry: Any?,
        args: List<Any?>,
        cfg: HookConfigSnapshot,
        knownPkgArgIndex: Int = -1
    ): String? {
        // 1. Check CallerIdentity argument if present
        for (arg in args) {
            if (arg != null && arg.javaClass.name.endsWith("CallerIdentity")) {
                extractPackageFromCallerIdentity(arg)?.let { return it }
            }
        }

        // 2. Check TelephonyRegistry$Record (callingPackage + callerUid)
        for (arg in args) {
            if (arg == null) continue
            val pkgField = findFieldInHierarchy(arg.javaClass, "callingPackage")
            val uidField = findFieldInHierarchy(arg.javaClass, "callerUid")
            if (pkgField != null || uidField != null) {
                val recordPkg = pkgField?.let { runCatching { it.get(arg) as? String }.getOrNull() }
                val recordUid = uidField?.let { runCatching { it.get(arg) as? Int }.getOrNull() }
                if (recordUid != null && recordUid >= 10000) {
                    val uidPackages = getPackagesForUid(registry, recordUid)
                    if (!uidPackages.isNullOrEmpty()) {
                        if (recordPkg != null && recordPkg in uidPackages) {
                            return recordPkg
                        }
                        return uidPackages.firstOrNull { cfg.isTarget(it) } ?: uidPackages.firstOrNull()
                    }
                }
                if (!recordPkg.isNullOrEmpty()) return recordPkg
            }
        }

        // 3. Fall back to calling UID verification or known parameter index
        return extractPackageNameFromArgs(registry, args, cfg, knownPkgArgIndex)
    }

    private fun extractPackageFromCallerIdentity(identity: Any): String? {
        return runCatching {
            val m = findMethodInHierarchy(identity.javaClass, "getPackageName")
            m?.invoke(identity) as? String
        }.getOrNull()
    }

    /**
     * Resolves Context from mContext, mInjector.getContext(), or ActivityThread.currentApplication()
     * (with ActivityThread.currentActivityThread().getSystemContext() fallback).
     */
    private fun resolveContext(serviceInstance: Any?): Context? {
        if (serviceInstance != null) {
            val fromField = runCatching {
                findFieldInHierarchy(serviceInstance.javaClass, "mContext")?.get(serviceInstance) as? Context
            }.getOrNull()
            if (fromField != null) return fromField

            val fromInjector = runCatching {
                val injector = findFieldInHierarchy(serviceInstance.javaClass, "mInjector")?.get(serviceInstance)
                    ?: return@runCatching null
                findMethodInHierarchy(injector.javaClass, "getContext")?.invoke(injector) as? Context
            }.getOrNull()
            if (fromInjector != null) return fromInjector
        }

        val fromApp = runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            val currentApp = atClass.getMethod("currentApplication").invoke(null) as? Context
            if (currentApp != null) return@runCatching currentApp
            val at = atClass.getMethod("currentActivityThread").invoke(null) ?: return@runCatching null
            atClass.getMethod("getSystemContext").invoke(at) as? Context
        }.getOrNull()
        return fromApp
    }

    private fun getPackagesForUid(serviceInstance: Any?, uid: Int): Array<String>? {
        if (uid < 10000) return null
        return runCatching {
            val ctx = resolveContext(serviceInstance) ?: return@runCatching null
            ctx.packageManager?.getPackagesForUid(uid)
        }.getOrNull()
    }

    private fun resolveVerifiedPackageFromUidPackages(
        args: List<Any?>,
        uidPackages: Array<String>,
        cfg: HookConfigSnapshot
    ): String? {
        // If an explicit String argument exists in uidPackages, return that exact verified package
        for (arg in args) {
            if (arg is String && arg !in KNOWN_PROVIDERS && arg in uidPackages) {
                return arg
            }
        }
        // Only fall back to scanning uidPackages when no explicit verified callingPackage exists
        return uidPackages.firstOrNull { cfg.isTarget(it) } ?: uidPackages.firstOrNull()
    }

    /**
     * Cached exact parameter-type method lookup up the class hierarchy.
     * Matches exact parameter types first, then checks assignability for interface/supertype params.
     */
    private fun findMethodInHierarchy(
        clazz: Class<*>,
        name: String,
        vararg paramTypes: Class<*>
    ): Method? {
        val key = MethodKey(clazz, name, paramTypes.toList())
        methodCache[key]?.let { cached ->
            return if (cached === NONE) null else cached as Method
        }

        var found: Method? = null
        // Pass 1: exact parameter type match
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java && found == null) {
            safeDeclaredMethods(cur).firstOrNull { m ->
                m.name == name && m.parameterTypes.contentEquals(paramTypes)
            }?.let {
                it.isAccessible = true
                found = it
            }
            cur = cur.superclass
        }
        // Pass 2: assignable parameter type match (handles subclass instances passed to interface/base param)
        if (found == null && paramTypes.isNotEmpty()) {
            cur = clazz
            while (cur != null && cur != Any::class.java && found == null) {
                safeDeclaredMethods(cur).firstOrNull { m ->
                    m.name == name &&
                        m.parameterCount == paramTypes.size &&
                        m.parameterTypes.indices.all { idx -> m.parameterTypes[idx].isAssignableFrom(paramTypes[idx]) }
                }?.let {
                    it.isAccessible = true
                    found = it
                }
                cur = cur.superclass
            }
        }

        methodCache[key] = found ?: NONE
        return found
    }

    /**
     * Cached arity-only fallback strictly for hidden framework types whose parameter class
     * differs across AOSP/OEM builds and cannot be referenced at compile time.
     */
    private fun findMethodByArityFallback(clazz: Class<*>, name: String, paramCount: Int): Method? {
        val key = ArityMethodKey(clazz, name, paramCount)
        arityMethodCache[key]?.let { cached ->
            return if (cached === NONE) null else cached as Method
        }

        var found: Method? = null
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java && found == null) {
            safeDeclaredMethods(cur).firstOrNull { it.name == name && it.parameterCount == paramCount }?.let {
                it.isAccessible = true
                found = it
            }
            cur = cur.superclass
        }

        arityMethodCache[key] = found ?: NONE
        return found
    }

    private fun safeDeclaredMethods(clazz: Class<*>): List<Method> {
        return runCatching { clazz.declaredMethods.asList() }.getOrDefault(emptyList())
    }

    private fun safeMethods(clazz: Class<*>): List<Method> {
        return runCatching { clazz.methods.asList() }.getOrDefault(emptyList())
    }

    private fun safeDeclaredConstructors(clazz: Class<*>): List<Constructor<*>> {
        return runCatching { clazz.declaredConstructors.asList() }.getOrDefault(emptyList())
    }

    private fun findFieldInHierarchy(clazz: Class<*>, name: String): Field? {
        val key = FieldKey(clazz, name)
        fieldCache[key]?.let { cached ->
            return if (cached === NONE) null else cached as Field
        }

        var found: Field? = null
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java && found == null) {
            runCatching {
                val f = cur.getDeclaredField(name)
                f.isAccessible = true
                found = f
            }
            cur = cur.superclass
        }

        fieldCache[key] = found ?: NONE
        return found
    }
}
