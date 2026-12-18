package io.github.aeroloc.xposed.hook

import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import io.github.aeroloc.xposed.model.CoordValidator
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom

object LocationSynthesizer {
    internal const val JITTER_BUCKET_MS = 1500L
    private const val MAX_JITTER_CACHE_ENTRIES = 64

    internal data class JitterOffset(
        val bucket: Long,
        val latJitter: Double,
        val lngJitter: Double,
        val altJitter: Double,
        val accJitter: Float
    )

    private val jitterCache = ConcurrentHashMap<String, JitterOffset>()

    @Volatile
    internal var elapsedMsProvider: () -> Long = { SystemClock.elapsedRealtime() }

    internal fun clearJitterCacheForTesting() {
        jitterCache.clear()
    }

    internal fun resolveJitterOffset(
        jitterEnabled: Boolean,
        provider: String,
        packageName: String?,
        nowMs: Long = elapsedMsProvider()
    ): JitterOffset {
        if (!jitterEnabled) {
            return JitterOffset(bucket = 0L, latJitter = 0.0, lngJitter = 0.0, altJitter = 0.0, accJitter = 0f)
        }
        val bucket = nowMs / JITTER_BUCKET_MS
        val cacheKey = "$provider:${packageName.orEmpty()}"
        val cached = jitterCache[cacheKey]
        if (cached != null && cached.bucket == bucket) {
            return cached
        }
        if (jitterCache.size >= MAX_JITTER_CACHE_ENTRIES) {
            jitterCache.clear()
        }
        val rng = ThreadLocalRandom.current()
        // ~1.5m realistic GNSS drift cached per 1500ms bucket so consecutive reads remain smooth
        val fresh = JitterOffset(
            bucket = bucket,
            latJitter = rng.nextDouble(-0.000014, 0.000014),
            lngJitter = rng.nextDouble(-0.000014, 0.000014),
            altJitter = rng.nextDouble(-0.6, 0.6),
            accJitter = rng.nextFloat() * 3.5f
        )
        jitterCache[cacheKey] = fresh
        return fresh
    }

    /**
     * Synthesizes a realistic, non-mock Location for a targeted package.
     * Applies final defense-in-depth CoordValidator sanitization before constructing the Location.
     * Does not fabricate GNSS satellite/Cn0 extras so spoofed fixes never contradict filtered GNSS callbacks.
     */
    fun createLocation(
        config: HookConfigSnapshot,
        packageName: String?,
        provider: String? = LocationManager.GPS_PROVIDER,
        template: Location? = null
    ): Location {
        val resolvedProvider = when {
            !provider.isNullOrBlank() -> provider
            template != null && !template.provider.isNullOrBlank() -> template.provider!!
            else -> LocationManager.GPS_PROVIDER
        }

        val isGnssOrFused = resolvedProvider == LocationManager.GPS_PROVIDER ||
            resolvedProvider == "fused"

        val base = config.resolveCoord(packageName)
        val safeLat = CoordValidator.sanitizeLat(base.latitude)
        val safeLng = CoordValidator.sanitizeLng(base.longitude)
        val safeAlt = CoordValidator.sanitizeAlt(base.altitude)
        val safeAccuracy = CoordValidator.sanitizeAccuracy(config.accuracy)
        val safeSpeed = CoordValidator.sanitizeSpeed(config.speed)
        val safeBearing = CoordValidator.sanitizeBearing(config.bearing)

        val jitter = resolveJitterOffset(config.jitterEnabled, resolvedProvider, packageName)

        val loc = Location(resolvedProvider).apply {
            latitude = (safeLat + jitter.latJitter).coerceIn(-89.999999, 89.999999)
            longitude = ((safeLng + jitter.lngJitter + 540.0) % 360.0) - 180.0
            accuracy = if (isGnssOrFused) {
                safeAccuracy.coerceIn(1.5f, 25f) + jitter.accJitter
            } else {
                // Network provider typically reports broader horizontal accuracy
                (safeAccuracy.coerceIn(8f, 40f) + jitter.accJitter * 2f)
            }
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()

            if (isGnssOrFused) {
                altitude = CoordValidator.sanitizeAlt(safeAlt + jitter.altJitter)
                verticalAccuracyMeters = (accuracy * 1.4f).coerceAtLeast(2.0f)

                // Only populate speed/bearing when actively moving to avoid stationary fingerprint
                if (safeSpeed > 0.05f) {
                    speed = safeSpeed
                    bearing = safeBearing
                    speedAccuracyMetersPerSecond = 0.4f
                    bearingAccuracyDegrees = 6.0f
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                isMock = false
            }
        }

        // Defensive reflection fallback for hidden setIsFromMockProvider(false) if present
        runCatching {
            val method = Location::class.java.getMethod("setIsFromMockProvider", Boolean::class.javaPrimitiveType)
            method.invoke(loc, false)
        }
        return loc
    }

    /**
     * Creates a fresh android.location.LocationResult wrapping our spoofed Location.
     */
    fun createLocationResult(
        classLoader: ClassLoader,
        config: HookConfigSnapshot,
        packageName: String?,
        originalResult: Any?,
        fallbackProvider: String? = null
    ): Any? {
        val originalLoc = extractFirstLocation(originalResult)
        val provider = originalLoc?.provider ?: fallbackProvider ?: LocationManager.GPS_PROVIDER
        val spoofed = createLocation(config, packageName, provider, originalLoc)

        return runCatching {
            val lrClass = Class.forName("android.location.LocationResult", false, classLoader)
            val declaredMethods = runCatching { lrClass.declaredMethods.asList() }.getOrDefault(emptyList())
            // Prefer LocationResult.create(List<Location>)
            val createList = declaredMethods.firstOrNull { m ->
                m.name == "create" && m.parameterCount == 1 && List::class.java.isAssignableFrom(m.parameterTypes[0])
            }
            if (createList != null) {
                createList.isAccessible = true
                return@runCatching createList.invoke(null, listOf(spoofed))
            }
            // Fallback: LocationResult.create(Location...) or wrap(Location...)
            val createArray = declaredMethods.firstOrNull { m ->
                (m.name == "create" || m.name == "wrap") &&
                    m.parameterCount == 1 &&
                    m.parameterTypes[0].isArray &&
                    m.parameterTypes[0].componentType == Location::class.java
            }
            if (createArray != null) {
                createArray.isAccessible = true
                return@runCatching createArray.invoke(null, arrayOf(spoofed))
            }
            null
        }.getOrNull()
    }

    private fun extractFirstLocation(locationResult: Any?): Location? {
        if (locationResult == null) return null
        return runCatching {
            val methods = runCatching { locationResult.javaClass.methods.asList() }.getOrDefault(emptyList())
            val getLast = methods.firstOrNull {
                it.name == "getLastLocation" && it.parameterCount == 0
            }
            if (getLast != null) {
                return@runCatching getLast.invoke(locationResult) as? Location
            }
            val getMethod = methods.firstOrNull {
                it.name == "get" && it.parameterCount == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
            }
            getMethod?.invoke(locationResult, 0) as? Location
        }.getOrNull()
    }
}
