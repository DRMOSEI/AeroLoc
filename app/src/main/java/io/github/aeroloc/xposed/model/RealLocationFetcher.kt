package io.github.aeroloc.xposed.model

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/**
 * Fetches the device's genuine real WGS-84 location via LocationManager for the "locate to real position" control.
 *
 * Unlike cached getLastKnownLocation/getCurrentLocation calls (which may return stale or previously spoofed
 * system NLP / fused fixes), this requests live updates across enabled providers, filters out pre-request cached
 * and mock-flagged locations, prioritizes hardware GNSS, and defers network/fused fixes that match recently
 * mocked coordinates long enough for a fresh GPS or Wi-Fi/Cell fix to arrive.
 */
object RealLocationFetcher {
    data class RealLocationFix(
        val latitude: Double,
        val longitude: Double,
        val altitude: Double?,
        val accuracyMeters: Float,
        val provider: String
    )

    internal data class CandidateSample(
        val fix: RealLocationFix,
        val elapsedRealtimeNanos: Long,
        val wallTimeMs: Long,
        val isMock: Boolean
    )

    internal enum class LiveCandidateDecision {
        REJECT,
        DEFER_NEAR_MOCK,
        ACCEPT_IMMEDIATELY
    }

    internal const val LIVE_FIX_TIMEOUT_MS = 10_000L
    internal const val NEAR_MOCK_CONFIRM_MS = 4_500L
    internal const val FRESH_SKEW_TOLERANCE_NANOS = 250_000_000L
    internal const val FRESH_WALL_TOLERANCE_MS = 1_500L
    internal const val MOCK_PROXIMITY_METERS = 150.0

    private val CANDIDATE_PROVIDERS = listOf(
        LocationManager.GPS_PROVIDER,
        LocationManager.NETWORK_PROVIDER,
        LocationManager.FUSED_PROVIDER
    )

    @SuppressLint("MissingPermission")
    suspend fun getCurrentLocation(
        context: Context,
        avoidMockCoords: List<LatLng> = emptyList(),
        spoofingActive: Boolean = false
    ): Result<RealLocationFix> {
        val lm = context.getSystemService(LocationManager::class.java)
            ?: return Result.failure(IllegalStateException("系统定位服务不可用"))

        val enabledProviders = CANDIDATE_PROVIDERS.filter { provider ->
            runCatching {
                lm.allProviders.contains(provider) && lm.isProviderEnabled(provider)
            }.getOrDefault(false)
        }
        if (enabledProviders.isEmpty()) {
            return Result.failure(IllegalStateException("系统定位已关闭，请先在系统设置中开启位置信息"))
        }

        val requestStartElapsedNanos = SystemClock.elapsedRealtimeNanos()
        val requestStartWallMs = System.currentTimeMillis()

        // Always request fresh live updates rather than returning stale/poisoned getLastKnownLocation directly.
        val liveFix = requestFreshLiveFix(
            context = context,
            lm = lm,
            providers = enabledProviders,
            requestStartElapsedNanos = requestStartElapsedNanos,
            requestStartWallMs = requestStartWallMs,
            avoidMockCoords = avoidMockCoords,
            spoofingActive = spoofingActive
        )
        if (liveFix != null) {
            return Result.success(liveFix)
        }

        // Last-resort fallback: only accept a non-mock cached fix that does not match active mock coordinates.
        val lastKnownSamples = enabledProviders.mapNotNull { provider ->
            runCatching { lm.getLastKnownLocation(provider) }.getOrNull()?.toCandidateSample(provider)
        }
        val fallback = selectFallbackLastKnown(
            samples = lastKnownSamples,
            avoidMockCoords = avoidMockCoords,
            spoofingActive = spoofingActive
        )
        return if (fallback != null) {
            Result.success(fallback)
        } else {
            Result.failure(
                IllegalStateException(
                    if (spoofingActive) {
                        "暂时无法获取真实位置，请确保网络/GPS 信号良好后重试"
                    } else {
                        "暂时无法获取真实位置，请稍后重试"
                    }
                )
            )
        }
    }

    internal fun evaluateLiveCandidate(
        sample: CandidateSample,
        requestStartElapsedNanos: Long,
        requestStartWallMs: Long,
        avoidMockCoords: List<LatLng>,
        spoofingActive: Boolean
    ): LiveCandidateDecision {
        if (sample.isMock) return LiveCandidateDecision.REJECT
        if (!CoordValidator.isValidLat(sample.fix.latitude) || !CoordValidator.isValidLng(sample.fix.longitude)) {
            return LiveCandidateDecision.REJECT
        }

        val isFresh = when {
            sample.elapsedRealtimeNanos > 0L && requestStartElapsedNanos > 0L ->
                sample.elapsedRealtimeNanos >= (requestStartElapsedNanos - FRESH_SKEW_TOLERANCE_NANOS)
            sample.wallTimeMs > 0L && requestStartWallMs > 0L ->
                sample.wallTimeMs >= (requestStartWallMs - FRESH_WALL_TOLERANCE_MS)
            else -> true
        }
        if (!isFresh) return LiveCandidateDecision.REJECT

        // Hardware GNSS comes directly from the HAL and cannot be polluted by NLP/Fused in-memory cache.
        if (sample.fix.provider == LocationManager.GPS_PROVIDER) {
            return LiveCandidateDecision.ACCEPT_IMMEDIATELY
        }

        // When spoofing is active (or recently active), a network/fused fix landing right on a recently mocked
        // coordinate may be a re-stamped NLP cache echo; defer briefly to let GPS or a fresh Wi-Fi/Cell scan win.
        if (spoofingActive && isNearAnyCoord(sample.fix.latitude, sample.fix.longitude, avoidMockCoords)) {
            return LiveCandidateDecision.DEFER_NEAR_MOCK
        }

        return LiveCandidateDecision.ACCEPT_IMMEDIATELY
    }

    internal fun selectFallbackLastKnown(
        samples: List<CandidateSample>,
        avoidMockCoords: List<LatLng>,
        spoofingActive: Boolean
    ): RealLocationFix? {
        val eligible = samples.filter { sample ->
            !sample.isMock &&
                CoordValidator.isValidLat(sample.fix.latitude) &&
                CoordValidator.isValidLng(sample.fix.longitude) &&
                (!spoofingActive || !isNearAnyCoord(sample.fix.latitude, sample.fix.longitude, avoidMockCoords))
        }
        if (eligible.isEmpty()) return null

        val recencyComparator = compareBy<CandidateSample>(
            { it.elapsedRealtimeNanos > 0L },
            { it.elapsedRealtimeNanos },
            { it.wallTimeMs }
        )

        // Prefer unpoisoned hardware GPS first, otherwise pick the freshest eligible fix.
        val gps = eligible
            .filter { it.fix.provider == LocationManager.GPS_PROVIDER }
            .maxWithOrNull(recencyComparator)
        if (gps != null) return gps.fix

        return eligible.maxWithOrNull(recencyComparator)?.fix
    }

    internal fun isNearAnyCoord(lat: Double, lng: Double, targets: List<LatLng>): Boolean {
        if (targets.isEmpty()) return false
        return targets.any { target ->
            CoordTransform.haversineMeters(lat, lng, target.lat, target.lng) < MOCK_PROXIMITY_METERS
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestFreshLiveFix(
        context: Context,
        lm: LocationManager,
        providers: List<String>,
        requestStartElapsedNanos: Long,
        requestStartWallMs: Long,
        avoidMockCoords: List<LatLng>,
        spoofingActive: Boolean
    ): RealLocationFix? {
        val deferredNearMock = AtomicReference<RealLocationFix?>(null)
        val liveResult = withTimeoutOrNull(LIVE_FIX_TIMEOUT_MS) {
            suspendCancellableCoroutine<RealLocationFix?> { cont ->
                val resumed = AtomicBoolean(false)
                val mainHandler = Handler(Looper.getMainLooper())
                val mainExecutor = ContextCompat.getMainExecutor(context)
                val registeredListeners = mutableListOf<LocationListener>()
                val confirmScheduled = AtomicBoolean(false)
                var confirmRunnable: Runnable? = null

                fun cleanup() {
                    confirmRunnable?.let { mainHandler.removeCallbacks(it) }
                    confirmRunnable = null
                    registeredListeners.forEach { listener ->
                        runCatching { lm.removeUpdates(listener) }
                    }
                    registeredListeners.clear()
                }

                fun finish(result: RealLocationFix?) {
                    if (resumed.compareAndSet(false, true)) {
                        cleanup()
                        if (cont.isActive) cont.resume(result)
                    }
                }

                cont.invokeOnCancellation { cleanup() }

                val request = LocationRequest.Builder(500L)
                    .setMinUpdateIntervalMillis(0L)
                    .setMinUpdateDistanceMeters(0f)
                    .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
                    .build()

                var activeCount = 0
                providers.forEach { provider ->
                    if (resumed.get()) return@forEach
                    val listener = LocationListener { location ->
                        if (resumed.get()) return@LocationListener
                        val sample = location.toCandidateSample(provider) ?: return@LocationListener
                        when (
                            evaluateLiveCandidate(
                                sample = sample,
                                requestStartElapsedNanos = requestStartElapsedNanos,
                                requestStartWallMs = requestStartWallMs,
                                avoidMockCoords = avoidMockCoords,
                                spoofingActive = spoofingActive
                            )
                        ) {
                            LiveCandidateDecision.REJECT -> Unit
                            LiveCandidateDecision.ACCEPT_IMMEDIATELY -> finish(sample.fix)
                            LiveCandidateDecision.DEFER_NEAR_MOCK -> {
                                // Prefer network over fused if both emit near-mock candidates while waiting.
                                val prev = deferredNearMock.get()
                                if (prev == null ||
                                    (prev.provider == LocationManager.FUSED_PROVIDER &&
                                        sample.fix.provider == LocationManager.NETWORK_PROVIDER)
                                ) {
                                    deferredNearMock.set(sample.fix)
                                }
                                if (confirmScheduled.compareAndSet(false, true)) {
                                    val task = Runnable {
                                        finish(deferredNearMock.get())
                                    }
                                    confirmRunnable = task
                                    mainHandler.postDelayed(task, NEAR_MOCK_CONFIRM_MS)
                                }
                            }
                        }
                    }

                    val registered = runCatching {
                        lm.requestLocationUpdates(provider, request, mainExecutor, listener)
                        true
                    }.recoverCatching {
                        lm.requestLocationUpdates(provider, 500L, 0f, listener, Looper.getMainLooper())
                        true
                    }.getOrDefault(false)

                    if (registered) {
                        registeredListeners.add(listener)
                        activeCount++
                    }
                }

                if (activeCount == 0) {
                    finish(null)
                }
            }
        }
        return liveResult ?: deferredNearMock.get()
    }

    private fun Location.toCandidateSample(fallbackProvider: String): CandidateSample? {
        val fix = toRealFix(fallbackProvider) ?: return null
        val mockFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { isMock }.getOrDefault(false)
        } else {
            @Suppress("DEPRECATION")
            runCatching { isFromMockProvider }.getOrDefault(false)
        }
        val elapsedNanos = runCatching { elapsedRealtimeNanos }.getOrDefault(0L)
        return CandidateSample(
            fix = fix,
            elapsedRealtimeNanos = elapsedNanos,
            wallTimeMs = time,
            isMock = mockFlag
        )
    }

    private fun Location.toRealFix(fallbackProvider: String = "unknown"): RealLocationFix? {
        if (!CoordValidator.isValidLat(latitude) || !CoordValidator.isValidLng(longitude)) return null
        val alt = if (hasAltitude() && altitude.isFinite()) altitude else null
        return RealLocationFix(
            latitude = latitude,
            longitude = longitude,
            altitude = alt,
            accuracyMeters = if (hasAccuracy() && accuracy.isFinite()) accuracy else 0f,
            provider = provider?.takeIf { it.isNotBlank() } ?: fallbackProvider
        )
    }
}
