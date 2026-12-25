package io.github.aeroloc.xposed.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import io.github.aeroloc.xposed.model.AppOverride
import io.github.aeroloc.xposed.model.CoordSystem
import io.github.aeroloc.xposed.model.CoordTransform
import io.github.aeroloc.xposed.model.CoordValidator
import io.github.aeroloc.xposed.model.FavoriteLocation
import io.github.aeroloc.xposed.model.HookedTargetSnapshot
import io.github.aeroloc.xposed.model.LatLng
import io.github.aeroloc.xposed.model.LoopMode
import io.github.aeroloc.xposed.model.MockConfig
import io.github.aeroloc.xposed.model.RouteWaypoint
import io.github.aeroloc.xposed.model.SearchProvider
import io.github.aeroloc.xposed.model.TileProvider
import io.github.aeroloc.xposed.model.XposedEngineStatus
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.HotReloadResult
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

object AeroLocRepository {
    private const val LOCAL_DISK_FLUSH_INTERVAL_MS = 5_000L
    private const val MAX_RECENT_MOCK_COORDS = 8
    private const val RECENT_MOCK_DEDUPE_METERS = 25.0
    private const val RECENT_SPOOFING_WINDOW_MS = 120_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val registrationLock = Any()
    // Service callbacks can arrive while libxposed holds its own listener lock.
    private val serviceLock = Any()
    private val realLocateBypassMutex = Mutex()
    private val recentMockLock = Any()
    private val recentMockCoords = ArrayDeque<LatLng>()

    @Volatile
    private var lastSpoofingActiveElapsedMs: Long = 0L

    // Dedicated single-threaded preferences writer with monotonic revision guards (H5)
    private val prefsWriteExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "AeroLoc-PrefsWriter").apply { isDaemon = true }
    }
    private var lastWrittenRemoteRevision: Long = -1L
    private var lastWrittenLocalRevision: Long = -1L

    private var appContext: Context? = null
    @Volatile
    private var xposedService: XposedService? = null
    @Volatile
    private var remotePrefs: SharedPreferences? = null
    @Volatile
    private var serviceRegistered = false
    @Volatile
    private var localStateLoaded = false
    @Volatile
    private var localReconciledWithRemote = false
    @Volatile
    private var lastLocalDiskFlushMs: Long = 0L

    private val _config = MutableStateFlow(MockConfig())
    val config: StateFlow<MockConfig> = _config.asStateFlow()

    private val _engineStatus = MutableStateFlow(XposedEngineStatus(selinuxStatus = readSelinuxStatus()))
    val engineStatus: StateFlow<XposedEngineStatus> = _engineStatus.asStateFlow()

    private val _coordSystem = MutableStateFlow(CoordSystem.WGS84)
    val coordSystem: StateFlow<CoordSystem> = _coordSystem.asStateFlow()

    private val _tileProvider = MutableStateFlow(TileProvider.AMAP_STANDARD)
    val tileProvider: StateFlow<TileProvider> = _tileProvider.asStateFlow()

    private val _favorites = MutableStateFlow<List<FavoriteLocation>>(emptyList())
    val favorites: StateFlow<List<FavoriteLocation>> = _favorites.asStateFlow()

    private val _waypoints = MutableStateFlow<List<RouteWaypoint>>(emptyList())
    val waypoints: StateFlow<List<RouteWaypoint>> = _waypoints.asStateFlow()

    private val _routeSpeedMps = MutableStateFlow(1.4f)
    val routeSpeedMps: StateFlow<Float> = _routeSpeedMps.asStateFlow()

    private val _loopMode = MutableStateFlow(LoopMode.LOOP)
    val loopMode: StateFlow<LoopMode> = _loopMode.asStateFlow()

    private val _joystickOpacity = MutableStateFlow(0.88f)
    val joystickOpacity: StateFlow<Float> = _joystickOpacity.asStateFlow()

    private val _joystickSizeDp = MutableStateFlow(148f)
    val joystickSizeDp: StateFlow<Float> = _joystickSizeDp.asStateFlow()

    private val _darkModeOverride = MutableStateFlow(-1)
    val darkModeOverride: StateFlow<Int> = _darkModeOverride.asStateFlow()

    private val _defaultSearchProvider = MutableStateFlow(SearchProvider.TENCENT)
    val defaultSearchProvider: StateFlow<SearchProvider> = _defaultSearchProvider.asStateFlow()

    private val _amapApiKey = MutableStateFlow("")
    val amapApiKey: StateFlow<String> = _amapApiKey.asStateFlow()

    private val _tencentApiKey = MutableStateFlow("")
    val tencentApiKey: StateFlow<String> = _tencentApiKey.asStateFlow()

    private val _baiduApiKey = MutableStateFlow("")
    val baiduApiKey: StateFlow<String> = _baiduApiKey.asStateFlow()

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        ensureLocalStateLoaded(app)
        registerXposedServiceIfNeeded()
    }

    private fun recordMockCoordIfActive(cfg: MockConfig) {
        if (cfg.enabled && cfg.targetPackages.isNotEmpty()) {
            lastSpoofingActiveElapsedMs = SystemClock.elapsedRealtime()
            recordMockCoord(cfg.latitude, cfg.longitude)
        }
    }

    private fun recordMockCoord(lat: Double, lng: Double) {
        if (!CoordValidator.isValidLat(lat) || !CoordValidator.isValidLng(lng)) return
        synchronized(recentMockLock) {
            val iter = recentMockCoords.iterator()
            while (iter.hasNext()) {
                val existing = iter.next()
                if (CoordTransform.haversineMeters(existing.lat, existing.lng, lat, lng) < RECENT_MOCK_DEDUPE_METERS) {
                    iter.remove()
                }
            }
            recentMockCoords.addFirst(LatLng(lat, lng))
            while (recentMockCoords.size > MAX_RECENT_MOCK_COORDS) {
                recentMockCoords.removeLast()
            }
        }
    }

    fun recentMockCoordinatesSnapshot(): List<LatLng> {
        return synchronized(recentMockLock) { recentMockCoords.toList() }
    }

    fun wasSpoofingRecentlyActive(windowMs: Long = RECENT_SPOOFING_WINDOW_MS): Boolean {
        val cur = _config.value
        if (cur.enabled && cur.targetPackages.isNotEmpty()) return true
        val lastMs = lastSpoofingActiveElapsedMs
        if (lastMs <= 0L) return false
        val elapsed = SystemClock.elapsedRealtime() - lastMs
        return elapsed in 0L..windowMs
    }

    private fun ensureLocalStateLoaded(app: Context) {
        if (!isUserUnlocked(app)) return
        if (!localStateLoaded) {
            localStateLoaded = true
            loadLocalUiState(app)
            if (remotePrefs == null) {
                readConfigFromPrefs(getLocalFallbackPrefs(app))?.let { loaded ->
                    val cleaned = if (loaded.nlpBypassUntilMs > 0L) {
                        loaded.copy(spoofSystemNlp = true, nlpBypassUntilMs = 0L)
                    } else {
                        loaded
                    }
                    _config.value = cleaned
                    recordMockCoordIfActive(cleaned)
                }
            }
        }
        // M9: Post-Direct-Boot unlock reconcile if RemotePreferences bound while device was still locked
        val rp = remotePrefs
        if (rp != null && !localReconciledWithRemote) {
            val localFallback = getLocalFallbackPrefs(app)
            if (localFallback != null) {
                runCatching {
                    reconcileLocalAndRemote(rp, localFallback)
                    markSyncHealthy()
                }.onFailure { err ->
                    recordSyncError("解锁后配置对账失败: ${err.message}")
                }
            }
        }
    }

    fun isUserUnlocked(context: Context): Boolean {
        val um = context.getSystemService(UserManager::class.java)
        return um?.isUserUnlocked ?: true
    }

    private fun getLocalUiPrefs(context: Context): SharedPreferences? {
        if (!isUserUnlocked(context)) return null
        return context.getSharedPreferences(ConfigKeys.LOCAL_UI_PREFS, Context.MODE_PRIVATE)
    }

    private fun getLocalFallbackPrefs(context: Context): SharedPreferences? {
        if (!isUserUnlocked(context)) return null
        return context.getSharedPreferences(ConfigKeys.PREFS_GROUP, Context.MODE_PRIVATE)
    }

    fun retryServiceRegistration() {
        appContext?.let { ensureLocalStateLoaded(it) }
        registerXposedServiceIfNeeded(force = xposedService == null)
        refreshEngineStatus()
    }

    private fun bindRemotePreferences(service: XposedService) = synchronized(serviceLock) {
        if (service !== xposedService || remotePrefs != null) return@synchronized
        runCatching {
            val rp = service.getRemotePreferences(ConfigKeys.PREFS_GROUP)
            val localFallback = appContext?.let { getLocalFallbackPrefs(it) }
            reconcileLocalAndRemote(rp, localFallback)
            remotePrefs = rp
            markSyncHealthy()
        }.onFailure { err ->
            recordSyncError("RemotePreferences 绑定/同步失败: ${err.message}")
        }
    }

    private fun registerXposedServiceIfNeeded(force: Boolean = false) {
        synchronized(registrationLock) {
            if (serviceRegistered && !force) return
            runCatching {
                XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
                    override fun onServiceBind(service: XposedService) {
                        synchronized(serviceLock) {
                            remotePrefs = null
                            localReconciledWithRemote = false
                            xposedService = service
                        }
                        refreshEngineStatus()
                    }

                    override fun onServiceDied(service: XposedService) {
                        synchronized(serviceLock) {
                            if (xposedService !== service) return
                            xposedService = null
                            remotePrefs = null
                            localReconciledWithRemote = false
                            serviceRegistered = false
                            _engineStatus.update {
                                it.copy(connected = false, runningTargets = emptyList(), scope = emptyList())
                            }
                        }
                    }
                })
                // Only mark registered AFTER registerListener succeeds without throwing
                serviceRegistered = true
            }.onFailure { err ->
                serviceRegistered = false
                recordSyncError("XposedService 注册失败: ${err.message}")
            }
        }
    }

    /**
     * Revision-based conflict resolution between local fallback prefs and RemotePreferences.
     */
    private fun reconcileLocalAndRemote(
        rp: SharedPreferences,
        localPrefs: SharedPreferences? = appContext?.let { getLocalFallbackPrefs(it) }
    ) {
        val pendingLocalSync = localPrefs?.getBoolean(ConfigKeys.KEY_PENDING_LOCAL_SYNC, false) ?: false
        val localDiskCfg = readConfigFromPrefs(localPrefs)
        val memCfg = _config.value
        val localCfg = if (localDiskCfg != null && localDiskCfg.revision > memCfg.revision) {
            localDiskCfg
        } else {
            memCfg
        }
        val remoteCfg = readConfigFromPrefs(rp)

        if (remoteCfg == null || pendingLocalSync || localCfg.revision > remoteCfg.revision) {
            val cleaned = if (localCfg.nlpBypassUntilMs > 0L) {
                localCfg.copy(spoofSystemNlp = true, nlpBypassUntilMs = 0L, revision = localCfg.revision + 1L)
            } else {
                localCfg
            }
            _config.value = cleaned
            recordMockCoordIfActive(cleaned)
            enqueueRemoteSnapshotWrite(rp, cleaned)
            localPrefs?.let { lp ->
                enqueueLocalSnapshotWrite(lp, cleaned, pendingLocalSync = false)
            }
        } else if (remoteCfg.nlpBypassUntilMs > 0L) {
            // Self-heal if the app was killed mid real-location NLP bypass.
            val healed = remoteCfg.copy(
                revision = remoteCfg.revision + 1L,
                updatedAt = System.currentTimeMillis(),
                spoofSystemNlp = true,
                nlpBypassUntilMs = 0L
            )
            _config.value = healed
            recordMockCoordIfActive(healed)
            enqueueRemoteSnapshotWrite(rp, healed)
            localPrefs?.let { lp ->
                enqueueLocalSnapshotWrite(lp, healed, pendingLocalSync = false)
            }
        } else {
            _config.value = remoteCfg
            recordMockCoordIfActive(remoteCfg)
            prefsWriteExecutor.execute {
                if (remoteCfg.revision > lastWrittenRemoteRevision) {
                    lastWrittenRemoteRevision = remoteCfg.revision
                }
            }
            localPrefs?.let { lp ->
                enqueueLocalSnapshotWrite(lp, remoteCfg, pendingLocalSync = false)
            }
        }
        if (localPrefs != null) localReconciledWithRemote = true
    }

    private fun markSyncHealthy() {
        _engineStatus.update { it.copy(syncHealthy = true, lastSyncError = null) }
    }

    private fun recordSyncError(message: String) {
        _engineStatus.update { it.copy(syncHealthy = false, lastSyncError = message) }
    }

    fun refreshEngineStatus() {
        appContext?.let { ensureLocalStateLoaded(it) }
        val svc = xposedService
        val selinux = readSelinuxStatus()
        if (svc == null) {
            _engineStatus.update {
                it.copy(
                    connected = false,
                    selinuxStatus = selinux,
                    runningTargets = emptyList()
                )
            }
            return
        }
        if (remotePrefs == null) bindRemotePreferences(svc)
        runCatching {
            val api = svc.apiVersion
            val props = svc.frameworkProperties
            val targets = if (api >= XposedService.API_102) {
                svc.runningTargets.map { target ->
                    HookedTargetSnapshot(
                        processName = target.processName,
                        uid = target.uid,
                        pid = target.pid,
                        stateName = target.state.name,
                        loadedVersionCode = target.loadedVersionCode,
                        rawTarget = target
                    )
                }
            } else {
                emptyList()
            }
            _engineStatus.update { prev ->
                if (svc !== xposedService) return@update prev
                prev.copy(
                    connected = true,
                    apiVersion = api,
                    frameworkName = svc.frameworkName,
                    frameworkVersion = svc.frameworkVersion,
                    frameworkVersionCode = svc.frameworkVersionCode,
                    hasSystemCap = (props and XposedService.PROP_CAP_SYSTEM) != 0L,
                    hasRemoteCap = (props and XposedService.PROP_CAP_REMOTE) != 0L,
                    scope = svc.scope,
                    runningTargets = targets,
                    selinuxStatus = selinux
                )
            }
        }.onFailure { err ->
            _engineStatus.update {
                if (svc !== xposedService) return@update it
                it.copy(
                    connected = false,
                    runningTargets = emptyList(),
                    selinuxStatus = selinux,
                    lastHotReloadMessage = "状态刷新异常: ${err.message}"
                )
            }
        }
    }

    private fun postToMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    fun triggerHotReload(targetSnapshot: HookedTargetSnapshot, onComplete: (String) -> Unit = {}) {
        val svc = xposedService
        val target = targetSnapshot.rawTarget as? HookedTarget
        if (svc == null || target == null) {
            postToMain { onComplete("XposedService 未就绪") }
            return
        }
        if (svc.apiVersion < XposedService.API_102) {
            postToMain { onComplete("当前框架 API ${svc.apiVersion} 不支持热重载 (需要 API 102)") }
            return
        }
        runCatching {
            // Explicit UI recovery also works when the framework won't reload unchanged code.
            // An enabled snapshot with a newer revision releases the existing soft-reboot fuse.
            if (targetSnapshot.isSystemServer && remotePrefs != null && _config.value.enabled &&
                !realLocateBypassMutex.isLocked
            ) {
                updateConfig { it }
            }
            val extras = Bundle().apply {
                putLong("trigger_timestamp", System.currentTimeMillis())
                putString("source", "aeroloc_ui")
            }
            svc.hotReloadModule(target, extras) { reloadedTarget, result ->
                val msg = when (result.status) {
                    HotReloadResult.Status.SUCCEEDED -> "${reloadedTarget.processName} 热重载成功"
                    HotReloadResult.Status.FAILED -> "${reloadedTarget.processName} 热重载失败: ${result.message ?: "旧模块拒绝重载"}"
                    HotReloadResult.Status.UNSUPPORTED -> "${reloadedTarget.processName} 不支持热重载"
                    HotReloadResult.Status.IN_PROGRESS -> "${reloadedTarget.processName} 正在热重载中"
                    HotReloadResult.Status.PROCESS_DIED -> "${reloadedTarget.processName} 进程已退出"
                }
                _engineStatus.update { it.copy(lastHotReloadMessage = msg) }
                refreshEngineStatus()
                mainHandler.post { onComplete(msg) }
            }
        }.onFailure { err ->
            val msg = "热重载请求异常: ${err.message}"
            _engineStatus.update { it.copy(lastHotReloadMessage = msg) }
            mainHandler.post { onComplete(msg) }
        }
    }

    /**
     * L3: Aggregates all per-target hot reload callbacks and invokes [onComplete] ONCE with a combined summary.
     */
    fun triggerHotReloadAll(onComplete: (String) -> Unit = {}) {
        refreshEngineStatus()
        val status = _engineStatus.value
        val targets = status.runningTargets
        if (targets.isEmpty()) {
            postToMain { onComplete(status.systemWarning ?: "当前没有运行中的 Hook 目标进程") }
            return
        }
        val remaining = AtomicInteger(targets.size)
        val results = Collections.synchronizedList(mutableListOf<String>())
        if (status.systemTarget == null) results.add("未重载系统框架，定位可能不生效")
        targets.forEach { target ->
            triggerHotReload(target) { msg ->
                results.add(msg)
                if (remaining.decrementAndGet() == 0) {
                    val summary = synchronized(results) { results.joinToString("；") }
                    _engineStatus.update { it.copy(lastHotReloadMessage = summary) }
                    postToMain { onComplete(summary) }
                }
            }
        }
    }

    fun updateConfig(transform: (MockConfig) -> MockConfig) {
        val prev = _config.value
        val next = _config.updateAndGet { current ->
            val updated = transform(current)
            CoordValidator.sanitizeConfig(
                updated.copy(
                    revision = current.revision + 1L,
                    updatedAt = System.currentTimeMillis(),
                    nlpBypassUntilMs = 0L
                )
            )
        }
        if (prev.enabled && prev.targetPackages.isNotEmpty()) {
            recordMockCoordIfActive(prev)
        }
        recordMockCoordIfActive(next)
        syncConfig(next)
    }

    /**
     * Temporarily bypasses system NLP / GMS spoofing in RemotePreferences while AeroLoc fetches the
     * device's genuine real location, without toggling the user's persisted UI switch or unspoofing
     * explicit target apps. Carries an auto-expiring [MockConfig.nlpBypassUntilMs] TTL for crash safety
     * and always restores in a NonCancellable finally block.
     */
    suspend fun <T> withSystemNlpTemporarilyBypassed(
        bypassTtlMs: Long = 15_000L,
        propagationDelayMs: Long = 250L,
        block: suspend () -> T
    ): T = realLocateBypassMutex.withLock {
        val rp = remotePrefs
        val current = _config.value
        if (rp == null || !current.enabled || !current.spoofSystemNlp || current.targetPackages.isEmpty()) {
            return@withLock block()
        }

        val bumped = _config.updateAndGet { cur ->
            cur.copy(
                revision = cur.revision + 1L,
                updatedAt = System.currentTimeMillis()
            )
        }
        val bypassSnapshot = bumped.copy(
            spoofSystemNlp = false,
            nlpBypassUntilMs = System.currentTimeMillis() + bypassTtlMs
        )
        awaitRemoteSnapshotWrite(rp, bypassSnapshot)
        if (propagationDelayMs > 0L) {
            delay(propagationDelayMs)
        }

        try {
            block()
        } finally {
            withContext(NonCancellable) {
                val restoreRp = remotePrefs ?: rp
                val restored = _config.updateAndGet { cur ->
                    cur.copy(
                        revision = cur.revision + 1L,
                        updatedAt = System.currentTimeMillis(),
                        nlpBypassUntilMs = 0L
                    )
                }
                awaitRemoteSnapshotWrite(restoreRp, restored)
            }
        }
    }

    /**
     * Lightweight atomic live coordinate update path for continuous joystick & route ticks.
     * Funnels RemotePreferences and local fallback writes through [prefsWriteExecutor] with
     * monotonic revision guards so out-of-order writes can never clobber a newer revision.
     */
    fun updateLiveCoordinates(
        latitude: Double,
        longitude: Double,
        altitude: Double = _config.value.altitude,
        speed: Float = _config.value.speed,
        bearing: Float = _config.value.bearing,
        forceLocalFlush: Boolean = false,
        recordAsMock: Boolean = true
    ) {
        if (!CoordValidator.isValidLat(latitude) || !CoordValidator.isValidLng(longitude)) {
            return
        }
        val safeAlt = if (CoordValidator.isValidAlt(altitude)) altitude else _config.value.altitude
        val safeSpeed = CoordValidator.sanitizeSpeed(speed, _config.value.speed)
        val safeBearing = CoordValidator.sanitizeBearing(bearing, _config.value.bearing)

        val next = _config.updateAndGet { current ->
            current.copy(
                revision = current.revision + 1L,
                updatedAt = System.currentTimeMillis(),
                latitude = latitude,
                longitude = longitude,
                altitude = safeAlt,
                speed = safeSpeed,
                bearing = safeBearing
            )
        }

        if (recordAsMock) {
            recordMockCoordIfActive(next)
        }

        val rp = remotePrefs
        val hasRemote = rp != null
        if (rp != null) {
            enqueueRemoteLiveWrite(rp, next)
        }

        val now = SystemClock.elapsedRealtime()
        val shouldFlushDisk = forceLocalFlush ||
            !hasRemote ||
            safeSpeed <= 0.01f ||
            (now - lastLocalDiskFlushMs) >= LOCAL_DISK_FLUSH_INTERVAL_MS
        if (shouldFlushDisk) {
            lastLocalDiskFlushMs = now
            appContext?.let { ctx ->
                getLocalFallbackPrefs(ctx)?.let { lp ->
                    enqueueLocalSnapshotWrite(lp, next, pendingLocalSync = !hasRemote)
                }
            }
        }
    }

    fun flushLocalConfigNow() {
        val cfg = _config.value
        lastLocalDiskFlushMs = SystemClock.elapsedRealtime()
        val pending = remotePrefs == null
        appContext?.let { ctx ->
            getLocalFallbackPrefs(ctx)?.let { lp ->
                enqueueLocalSnapshotWrite(lp, cfg, pendingLocalSync = pending)
            }
        }
    }

    fun toggleTargetPackage(packageName: String, enabled: Boolean) {
        updateConfig { current ->
            val updated = current.targetPackages.toMutableSet()
            if (enabled) updated.add(packageName) else updated.remove(packageName)
            current.copy(targetPackages = updated)
        }
    }

    fun setAppOverride(override: AppOverride) {
        val safe = CoordValidator.sanitizeOverride(override)
        updateConfig { current ->
            val nextOverrides = current.appOverrides.toMutableMap()
            nextOverrides[safe.packageName] = safe
            val nextTargets = current.targetPackages.toMutableSet().apply { add(safe.packageName) }
            current.copy(targetPackages = nextTargets, appOverrides = nextOverrides)
        }
    }

    fun removeAppOverride(packageName: String) {
        updateConfig { current ->
            val nextOverrides = current.appOverrides.toMutableMap()
            nextOverrides.remove(packageName)
            current.copy(appOverrides = nextOverrides)
        }
    }

    private fun syncConfig(config: MockConfig) {
        val rp = remotePrefs
        val hasRemote = rp != null
        if (rp != null) {
            enqueueRemoteSnapshotWrite(rp, config)
        }
        lastLocalDiskFlushMs = SystemClock.elapsedRealtime()
        appContext?.let { ctx ->
            getLocalFallbackPrefs(ctx)?.let { lp ->
                enqueueLocalSnapshotWrite(lp, config, pendingLocalSync = !hasRemote)
            }
        }
    }

    private suspend fun awaitRemoteSnapshotWrite(rp: SharedPreferences, config: MockConfig) {
        val done = CompletableDeferred<Unit>()
        prefsWriteExecutor.execute {
            try {
                if (config.revision >= lastWrittenRemoteRevision) {
                    runCatching {
                        pushConfigToPrefs(rp, config, useCommit = true)
                        lastWrittenRemoteRevision = config.revision
                        markSyncHealthy()
                    }.onFailure { err ->
                        recordSyncError("远程配置同步失败: ${err.message}")
                    }
                }
            } finally {
                done.complete(Unit)
            }
        }
        done.await()
    }

    private fun enqueueRemoteLiveWrite(rp: SharedPreferences, config: MockConfig) {
        prefsWriteExecutor.execute {
            if (config.revision < lastWrittenRemoteRevision) return@execute
            runCatching {
                pushLivePacketToPrefs(rp, config)
                lastWrittenRemoteRevision = config.revision
                markSyncHealthy()
            }.onFailure { err ->
                recordSyncError("实时坐标推送失败: ${err.message}")
            }
        }
    }

    private fun enqueueRemoteSnapshotWrite(rp: SharedPreferences, config: MockConfig) {
        prefsWriteExecutor.execute {
            if (config.revision < lastWrittenRemoteRevision) return@execute
            runCatching {
                pushConfigToPrefs(rp, config, useCommit = true)
                lastWrittenRemoteRevision = config.revision
                markSyncHealthy()
            }.onFailure { err ->
                recordSyncError("远程配置同步失败: ${err.message}")
            }
        }
    }

    private fun enqueueLocalSnapshotWrite(
        lp: SharedPreferences,
        config: MockConfig,
        pendingLocalSync: Boolean
    ) {
        prefsWriteExecutor.execute {
            if (config.revision < lastWrittenLocalRevision) return@execute
            runCatching {
                pushConfigToPrefs(lp, config, pendingLocalSync = pendingLocalSync)
                lastWrittenLocalRevision = config.revision
            }.onFailure { err ->
                recordSyncError("本地配置落盘失败: ${err.message}")
            }
        }
    }

    /**
     * Single atomic putString write for live coordinate ticks to RemotePreferences.
     * Uses synchronous commit() on prefsWriteExecutor so write failures are never silently dropped.
     */
    private fun pushLivePacketToPrefs(prefs: SharedPreferences, config: MockConfig) {
        val packet = ConfigPacketCodec.encodeLivePacket(config)
        val committed = prefs.edit()
            .putString(ConfigKeys.KEY_LIVE_PACKET, packet)
            .commit()
        if (!committed) {
            val msg = "RemotePreferences commit() 返回 false (live rev=${config.revision})"
            recordSyncError(msg)
            throw IllegalStateException(msg)
        }
    }

    /**
     * Single atomic putString write for full configuration snapshots.
     * Uses synchronous commit() for RemotePreferences and apply() for local fallback prefs.
     */
    private fun pushConfigToPrefs(
        prefs: SharedPreferences,
        config: MockConfig,
        pendingLocalSync: Boolean? = null,
        useCommit: Boolean = false
    ) {
        val snapshotJson = ConfigPacketCodec.encodeConfigSnapshot(config)
        val editor = prefs.edit()
            .putString(ConfigKeys.KEY_CONFIG_SNAPSHOT, snapshotJson)
        if (pendingLocalSync != null) {
            editor.putBoolean(ConfigKeys.KEY_PENDING_LOCAL_SYNC, pendingLocalSync)
        }
        if (useCommit) {
            val committed = editor.commit()
            if (!committed) {
                val msg = "RemotePreferences commit() 返回 false (snapshot rev=${config.revision})"
                recordSyncError(msg)
                throw IllegalStateException(msg)
            }
        } else {
            editor.apply()
        }
    }

    private fun readConfigFromPrefs(prefs: SharedPreferences?): MockConfig? {
        if (prefs == null) return null
        val snapshotRaw = runCatching { prefs.getString(ConfigKeys.KEY_CONFIG_SNAPSHOT, null) }.getOrNull()
        val liveRaw = runCatching { prefs.getString(ConfigKeys.KEY_LIVE_PACKET, null) }.getOrNull()

        var resolved = ConfigPacketCodec.decodeConfigSnapshot(snapshotRaw)
        val live = ConfigPacketCodec.decodeLivePacket(liveRaw)
        if (resolved != null) {
            if (live != null && live.rev >= resolved.revision) {
                resolved = resolved.copy(
                    revision = live.rev,
                    updatedAt = live.ts,
                    latitude = live.lat,
                    longitude = live.lng,
                    altitude = live.alt,
                    speed = live.speed,
                    bearing = live.bearing
                )
            }
            return resolved
        }

        // Legacy migration fallback when KEY_CONFIG_SNAPSHOT is absent
        val all = runCatching { prefs.all }.getOrDefault(emptyMap())
        if (all.isEmpty()) return null

        val overrides = mutableMapOf<String, AppOverride>()
        all.forEach { (k, v) ->
            if (k.startsWith(ConfigKeys.KEY_APP_OVERRIDE_PREFIX) && v is String) {
                val pkg = k.removePrefix(ConfigKeys.KEY_APP_OVERRIDE_PREFIX)
                AppOverride.parse(pkg, v)?.let { overrides[pkg] = it }
            }
        }
        val legacyLat = CoordValidator.parseFiniteDouble(prefs.getString(ConfigKeys.KEY_LAT, null))
            ?: ConfigKeys.DEFAULT_LAT
        val legacyLng = CoordValidator.parseFiniteDouble(prefs.getString(ConfigKeys.KEY_LNG, null))
            ?: ConfigKeys.DEFAULT_LNG
        val legacyAlt = CoordValidator.parseFiniteDouble(prefs.getString(ConfigKeys.KEY_ALT, null))
            ?: ConfigKeys.DEFAULT_ALT

        val legacy = CoordValidator.sanitizeConfig(
            MockConfig(
                revision = live?.rev ?: 0L,
                updatedAt = live?.ts ?: 0L,
                enabled = prefs.getBoolean(ConfigKeys.KEY_ENABLED, false),
                latitude = live?.lat ?: legacyLat,
                longitude = live?.lng ?: legacyLng,
                altitude = live?.alt ?: legacyAlt,
                accuracy = prefs.getFloat(ConfigKeys.KEY_ACCURACY, ConfigKeys.DEFAULT_ACCURACY),
                speed = live?.speed ?: prefs.getFloat(ConfigKeys.KEY_SPEED, 0f),
                bearing = live?.bearing ?: prefs.getFloat(ConfigKeys.KEY_BEARING, 0f),
                jitterEnabled = prefs.getBoolean(ConfigKeys.KEY_JITTER_ENABLED, true),
                targetPackages = prefs.getStringSet(ConfigKeys.KEY_TARGET_PACKAGES, emptySet())?.toSet() ?: emptySet(),
                blockCellInfo = prefs.getBoolean(ConfigKeys.KEY_BLOCK_CELL_INFO, true),
                blockWifiScan = prefs.getBoolean(ConfigKeys.KEY_BLOCK_WIFI_SCAN, true),
                blockNmea = prefs.getBoolean(ConfigKeys.KEY_BLOCK_NMEA, true),
                spoofSystemNlp = prefs.getBoolean(ConfigKeys.KEY_SPOOF_SYSTEM_NLP, true),
                appOverrides = overrides
            )
        )
        return legacy
    }

    // --- Local UI preferences ---

    fun setCoordSystem(system: CoordSystem) {
        _coordSystem.value = system
        appContext?.let { getLocalUiPrefs(it)?.edit()?.putString(ConfigKeys.KEY_COORD_SYSTEM, system.name)?.apply() }
    }

    fun setTileProvider(provider: TileProvider) {
        _tileProvider.value = provider
        appContext?.let { getLocalUiPrefs(it)?.edit()?.putString(ConfigKeys.KEY_TILE_PROVIDER, provider.id)?.apply() }
    }

    fun setRouteSpeedMps(speedMps: Float) {
        val clamped = if (speedMps.isFinite()) speedMps.coerceIn(0.5f, 40f) else 1.4f
        _routeSpeedMps.value = clamped
        appContext?.let { getLocalUiPrefs(it)?.edit()?.putFloat(ConfigKeys.KEY_SPEED_MPS, clamped)?.apply() }
    }

    fun setLoopMode(mode: LoopMode) {
        _loopMode.value = mode
        appContext?.let { getLocalUiPrefs(it)?.edit()?.putString(ConfigKeys.KEY_LOOP_MODE, mode.name)?.apply() }
    }

    fun setJoystickOpacity(opacity: Float) {
        val clamped = if (opacity.isFinite()) opacity.coerceIn(0.35f, 1.0f) else 0.88f
        _joystickOpacity.value = clamped
        appContext?.let { getLocalUiPrefs(it)?.edit()?.putFloat(ConfigKeys.KEY_JOYSTICK_OPACITY, clamped)?.apply() }
    }

    fun setJoystickSizeDp(sizeDp: Float) {
        val clamped = if (sizeDp.isFinite()) sizeDp.coerceIn(112f, 200f) else 148f
        _joystickSizeDp.value = clamped
        appContext?.let { getLocalUiPrefs(it)?.edit()?.putFloat(ConfigKeys.KEY_JOYSTICK_SIZE, clamped)?.apply() }
    }

    fun setDarkModeOverride(mode: Int) {
        _darkModeOverride.value = mode
        appContext?.let { getLocalUiPrefs(it)?.edit()?.putInt(ConfigKeys.KEY_DARK_MODE_OVERRIDE, mode)?.apply() }
    }

    fun setDefaultSearchProvider(provider: SearchProvider) {
        _defaultSearchProvider.value = provider
        appContext?.let {
            getLocalUiPrefs(it)?.edit()
                ?.putString(ConfigKeys.KEY_DEFAULT_SEARCH_PROVIDER, provider.name)?.apply()
        }
    }

    fun setAmapApiKey(key: String) {
        val trimmed = key.trim()
        _amapApiKey.value = trimmed
        appContext?.let { getLocalUiPrefs(it)?.edit()?.putString(ConfigKeys.KEY_AMAP_API_KEY, trimmed)?.apply() }
    }

    fun setTencentApiKey(key: String) {
        val trimmed = key.trim()
        _tencentApiKey.value = trimmed
        appContext?.let { getLocalUiPrefs(it)?.edit()?.putString(ConfigKeys.KEY_TENCENT_API_KEY, trimmed)?.apply() }
    }

    fun setBaiduApiKey(key: String) {
        val trimmed = key.trim()
        _baiduApiKey.value = trimmed
        appContext?.let { getLocalUiPrefs(it)?.edit()?.putString(ConfigKeys.KEY_BAIDU_API_KEY, trimmed)?.apply() }
    }

    fun addFavorite(name: String, lat: Double, lng: Double, alt: Double) {
        if (!CoordValidator.isValidLat(lat) || !CoordValidator.isValidLng(lng)) return
        val safeAlt = CoordValidator.sanitizeAlt(alt)
        val item = FavoriteLocation(UUID.randomUUID().toString(), name.trim().ifEmpty { "收藏点" }, lat, lng, safeAlt)
        val updated = listOf(item) + _favorites.value
        _favorites.value = updated
        persistFavorites(updated)
    }

    fun removeFavorite(id: String) {
        val updated = _favorites.value.filterNot { it.id == id }
        _favorites.value = updated
        persistFavorites(updated)
    }

    fun addWaypoint(lat: Double, lng: Double, label: String = "") {
        if (!CoordValidator.isValidLat(lat) || !CoordValidator.isValidLng(lng)) return
        val index = _waypoints.value.size + 1
        val wp = RouteWaypoint(UUID.randomUUID().toString(), lat, lng, label.ifBlank { "航点 $index" })
        val updated = _waypoints.value + wp
        _waypoints.value = updated
        persistWaypoints(updated)
    }

    fun removeWaypoint(id: String) {
        val updated = _waypoints.value.filterNot { it.id == id }
        _waypoints.value = updated
        persistWaypoints(updated)
    }

    fun clearWaypoints() {
        _waypoints.value = emptyList()
        persistWaypoints(emptyList())
    }

    private fun persistFavorites(items: List<FavoriteLocation>) {
        val arr = JSONArray()
        items.forEach { fav ->
            arr.put(JSONObject().apply {
                put("id", fav.id)
                put("name", fav.name)
                put("lat", fav.latitude)
                put("lng", fav.longitude)
                put("alt", fav.altitude)
            })
        }
        appContext?.let { getLocalUiPrefs(it)?.edit()?.putString(ConfigKeys.KEY_FAVORITES_JSON, arr.toString())?.apply() }
    }

    private fun persistWaypoints(items: List<RouteWaypoint>) {
        val arr = JSONArray()
        items.forEach { wp ->
            arr.put(JSONObject().apply {
                put("id", wp.id)
                put("lat", wp.latitude)
                put("lng", wp.longitude)
                put("label", wp.label)
            })
        }
        appContext?.let { getLocalUiPrefs(it)?.edit()?.putString(ConfigKeys.KEY_WAYPOINTS_JSON, arr.toString())?.apply() }
    }

    private fun loadLocalUiState(context: Context) {
        val prefs = getLocalUiPrefs(context) ?: return
        _coordSystem.value = runCatching {
            CoordSystem.valueOf(prefs.getString(ConfigKeys.KEY_COORD_SYSTEM, CoordSystem.WGS84.name)!!)
        }.getOrDefault(CoordSystem.WGS84)

        val tileId = prefs.getString(ConfigKeys.KEY_TILE_PROVIDER, TileProvider.AMAP_STANDARD.id)
        _tileProvider.value = TileProvider.entries.firstOrNull { it.id == tileId } ?: TileProvider.AMAP_STANDARD

        _routeSpeedMps.value = prefs.getFloat(ConfigKeys.KEY_SPEED_MPS, 1.4f)
            .let { if (it.isFinite()) it.coerceIn(0.5f, 40f) else 1.4f }
        _loopMode.value = runCatching {
            LoopMode.valueOf(prefs.getString(ConfigKeys.KEY_LOOP_MODE, LoopMode.LOOP.name)!!)
        }.getOrDefault(LoopMode.LOOP)
        _joystickOpacity.value = prefs.getFloat(ConfigKeys.KEY_JOYSTICK_OPACITY, 0.88f)
            .let { if (it.isFinite()) it.coerceIn(0.35f, 1.0f) else 0.88f }
        _joystickSizeDp.value = prefs.getFloat(ConfigKeys.KEY_JOYSTICK_SIZE, 148f)
            .let { if (it.isFinite()) it.coerceIn(112f, 200f) else 148f }
        _darkModeOverride.value = prefs.getInt(ConfigKeys.KEY_DARK_MODE_OVERRIDE, -1)
        _defaultSearchProvider.value = runCatching {
            SearchProvider.valueOf(prefs.getString(ConfigKeys.KEY_DEFAULT_SEARCH_PROVIDER, SearchProvider.TENCENT.name)!!)
        }.getOrDefault(SearchProvider.TENCENT)
        _amapApiKey.value = prefs.getString(ConfigKeys.KEY_AMAP_API_KEY, "").orEmpty().trim()
        _tencentApiKey.value = prefs.getString(ConfigKeys.KEY_TENCENT_API_KEY, "").orEmpty().trim()
        _baiduApiKey.value = prefs.getString(ConfigKeys.KEY_BAIDU_API_KEY, "").orEmpty().trim()

        val favJson = prefs.getString(ConfigKeys.KEY_FAVORITES_JSON, null)
        if (!favJson.isNullOrBlank()) {
            runCatching {
                val arr = JSONArray(favJson)
                val list = mutableListOf<FavoriteLocation>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val lat = obj.getDouble("lat")
                    val lng = obj.getDouble("lng")
                    if (!CoordValidator.isValidLat(lat) || !CoordValidator.isValidLng(lng)) continue
                    val alt = CoordValidator.sanitizeAlt(obj.optDouble("alt", ConfigKeys.DEFAULT_ALT))
                    list.add(
                        FavoriteLocation(
                            id = obj.optString("id", UUID.randomUUID().toString()),
                            name = obj.optString("name", "收藏点"),
                            latitude = lat,
                            longitude = lng,
                            altitude = alt
                        )
                    )
                }
                _favorites.value = list
            }
        } else {
            val defaults = listOf(
                FavoriteLocation("seed_bj", "北京 · 天安门广场", 39.904200, 116.407400, 44.0),
                FavoriteLocation("seed_sh", "上海 · 陆家嘴", 31.239700, 121.499800, 12.0),
                FavoriteLocation("seed_tk", "东京 · 东京塔", 35.658581, 139.745433, 21.0)
            )
            _favorites.value = defaults
            persistFavorites(defaults)
        }

        val wpJson = prefs.getString(ConfigKeys.KEY_WAYPOINTS_JSON, null)
        if (!wpJson.isNullOrBlank()) {
            runCatching {
                val arr = JSONArray(wpJson)
                val list = mutableListOf<RouteWaypoint>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val lat = obj.getDouble("lat")
                    val lng = obj.getDouble("lng")
                    if (!CoordValidator.isValidLat(lat) || !CoordValidator.isValidLng(lng)) continue
                    list.add(
                        RouteWaypoint(
                            id = obj.optString("id", UUID.randomUUID().toString()),
                            latitude = lat,
                            longitude = lng,
                            label = obj.optString("label", "航点 ${i + 1}")
                        )
                    )
                }
                _waypoints.value = list
            }
        }
    }

    /**
     * Read-only SELinux status check. Never modifies SELinux and never guesses when unreadable.
     */
    fun readSelinuxStatus(): String {
        val reflected = runCatching {
            val clazz = Class.forName("android.os.SELinux")
            val isEnabled = clazz.getMethod("isSELinuxEnabled").invoke(null) as? Boolean ?: false
            if (!isEnabled) return@runCatching "Disabled"
            val isEnforced = clazz.getMethod("isSELinuxEnforced").invoke(null) as? Boolean ?: true
            if (isEnforced) "Enforcing" else "Permissive"
        }.getOrNull()
        if (reflected != null) return reflected

        return runCatching {
            val f = File("/sys/fs/selinux/enforce")
            if (!f.exists()) return@runCatching "未知 (无读取权限)"
            when (f.readText().trim()) {
                "1" -> "Enforcing"
                "0" -> "Permissive"
                else -> "未知 (无读取权限)"
            }
        }.getOrDefault("未知 (无读取权限)")
    }
}
