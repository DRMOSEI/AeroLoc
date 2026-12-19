package io.github.aeroloc.xposed.model

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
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

    private const val PROVIDER_TIMEOUT_MS = 7_000L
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

        for (provider in enabledProviders) {
            val fix = requestSingleFix(context, lm, provider)
            if (fix != null) return Result.success(fix)
        }

        val lastFix = enabledProviders
            .mapNotNull { provider ->
                runCatching { lm.getLastKnownLocation(provider) }.getOrNull()
            }
            .maxByOrNull { it.time }
            ?.toRealFix()
        return if (lastFix != null) {
            Result.success(lastFix)
        } else {
            Result.failure(IllegalStateException("暂时无法获取真实位置，请稍后重试"))
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestSingleFix(
        context: Context,
        lm: LocationManager,
        provider: String
    ): RealLocationFix? {
        return withTimeoutOrNull(PROVIDER_TIMEOUT_MS) {
            suspendCancellableCoroutine<RealLocationFix?> { cont ->
                val signal = CancellationSignal()
                cont.invokeOnCancellation { signal.cancel() }
                try {
                    lm.getCurrentLocation(
                        provider,
                        signal,
                        ContextCompat.getMainExecutor(context)
                    ) { location ->
                        if (cont.isActive) {
                            cont.resume(location?.toRealFix())
                        }
                    }
                } catch (err: SecurityException) {
                    if (cont.isActive) cont.resume(null)
                } catch (err: Throwable) {
                    if (cont.isActive) cont.resume(null)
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
