package io.github.aeroloc.xposed.model

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * Fetches the device's real WGS-84 location via LocationManager for the "locate to real position" control.
 * Requires ACCESS_FINE_LOCATION or ACCESS_COARSE_LOCATION granted by the caller.
 */
object RealLocationFetcher {
    data class RealLocationFix(
        val latitude: Double,
        val longitude: Double,
        val altitude: Double?,
        val accuracyMeters: Float,
        val provider: String
    )

    private const val CURRENT_FIX_TIMEOUT_MS = 8_000L
    private const val FRESH_LAST_KNOWN_MS = 30_000L
    private val CANDIDATE_PROVIDERS = listOf(
        LocationManager.FUSED_PROVIDER,
        LocationManager.NETWORK_PROVIDER,
        LocationManager.GPS_PROVIDER
    )

    @SuppressLint("MissingPermission")
    suspend fun getCurrentLocation(context: Context): Result<RealLocationFix> {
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

        val lastKnown = enabledProviders
            .mapNotNull { provider ->
                runCatching { lm.getLastKnownLocation(provider) }.getOrNull()
            }
            .filter { it.toRealFix() != null }
            .maxByOrNull { it.time }

        // Return a recent cached fix immediately instead of waiting for a fresh provider callback.
        val nowMs = System.currentTimeMillis()
        if (lastKnown != null && nowMs - lastKnown.time in 0..FRESH_LAST_KNOWN_MS) {
            lastKnown.toRealFix()?.let { return Result.success(it) }
        }

        // Query all enabled providers concurrently and take the first valid fix.
        val freshFix = requestFirstFix(context, lm, enabledProviders)
        if (freshFix != null) return Result.success(freshFix)

        val fallback = lastKnown?.toRealFix()
        return if (fallback != null) {
            Result.success(fallback)
        } else {
            Result.failure(IllegalStateException("暂时无法获取真实位置，请稍后重试"))
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestFirstFix(
        context: Context,
        lm: LocationManager,
        providers: List<String>
    ): RealLocationFix? {
        return withTimeoutOrNull(CURRENT_FIX_TIMEOUT_MS) {
            suspendCancellableCoroutine<RealLocationFix?> { cont ->
                val signals = providers.map { CancellationSignal() }
                val resumed = AtomicBoolean(false)
                val remaining = AtomicInteger(providers.size)

                fun cancelAll() {
                    signals.forEach { signal -> runCatching { signal.cancel() } }
                }

                fun finish(result: RealLocationFix?) {
                    if (resumed.compareAndSet(false, true)) {
                        cancelAll()
                        if (cont.isActive) cont.resume(result)
                    }
                }

                cont.invokeOnCancellation { cancelAll() }

                providers.forEachIndexed { index, provider ->
                    if (resumed.get()) return@forEachIndexed
                    val onResult: (Location?) -> Unit = { location ->
                        val fix = location?.toRealFix()
                        if (fix != null) {
                            finish(fix)
                        } else if (remaining.decrementAndGet() == 0) {
                            finish(null)
                        }
                    }
                    try {
                        lm.getCurrentLocation(
                            provider,
                            signals[index],
                            ContextCompat.getMainExecutor(context),
                            onResult
                        )
                    } catch (err: Throwable) {
                        onResult(null)
                    }
                }
            }
        }
    }

    private fun Location.toRealFix(): RealLocationFix? {
        if (!CoordValidator.isValidLat(latitude) || !CoordValidator.isValidLng(longitude)) return null
        val alt = if (hasAltitude() && altitude.isFinite()) altitude else null
        return RealLocationFix(
            latitude = latitude,
            longitude = longitude,
            altitude = alt,
            accuracyMeters = if (hasAccuracy() && accuracy.isFinite()) accuracy else 0f,
            provider = provider ?: "unknown"
        )
    }
}
