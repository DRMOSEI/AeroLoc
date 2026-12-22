package io.github.aeroloc.xposed.model

import io.github.aeroloc.xposed.data.ConfigKeys

/**
 * Unified numeric finiteness and range validation for all AeroLoc coordinate and config inputs.
 * Explicitly rejects NaN and +/-Infinity.
 */
object CoordValidator {
    const val MIN_LAT = -90.0
    const val MAX_LAT = 90.0
    const val MIN_LNG = -180.0
    const val MAX_LNG = 180.0
    const val MIN_ALT = -500.0
    const val MAX_ALT = 100_000.0
    const val MIN_ACCURACY = 1.0f
    const val MAX_ACCURACY = 500.0f
    const val MIN_SPEED = 0.0f
    const val MAX_SPEED = 500.0f

    fun parseFiniteDouble(text: String?): Double? {
        if (text.isNullOrBlank()) return null
        val value = text.trim().toDoubleOrNull() ?: return null
        return if (value.isFinite()) value else null
    }

    fun isValidLat(v: Double): Boolean = v.isFinite() && v in MIN_LAT..MAX_LAT

    fun isValidLng(v: Double): Boolean = v.isFinite() && v in MIN_LNG..MAX_LNG

    fun isValidAlt(v: Double): Boolean = v.isFinite() && v in MIN_ALT..MAX_ALT

    fun isValidAccuracy(v: Float): Boolean = v.isFinite() && v in MIN_ACCURACY..MAX_ACCURACY

    fun isValidSpeed(v: Float): Boolean = v.isFinite() && v in MIN_SPEED..MAX_SPEED

    fun sanitizeLat(v: Double, fallback: Double = ConfigKeys.DEFAULT_LAT): Double {
        return if (v.isFinite()) v.coerceIn(MIN_LAT, MAX_LAT) else fallback
    }

    fun sanitizeLng(v: Double, fallback: Double = ConfigKeys.DEFAULT_LNG): Double {
        return if (v.isFinite()) v.coerceIn(MIN_LNG, MAX_LNG) else fallback
    }

    fun sanitizeAlt(v: Double, fallback: Double = ConfigKeys.DEFAULT_ALT): Double {
        return if (v.isFinite()) v.coerceIn(MIN_ALT, MAX_ALT) else fallback
    }

    fun sanitizeAccuracy(v: Float, fallback: Float = ConfigKeys.DEFAULT_ACCURACY): Float {
        return if (v.isFinite()) v.coerceIn(MIN_ACCURACY, MAX_ACCURACY) else fallback
    }

    fun sanitizeSpeed(v: Float, fallback: Float = 0f): Float {
        return if (v.isFinite()) v.coerceIn(MIN_SPEED, MAX_SPEED) else fallback
    }

    fun sanitizeBearing(v: Float, fallback: Float = 0f): Float {
        if (!v.isFinite()) return fallback
        val normalized = ((v % 360f) + 360f) % 360f
        return if (normalized == 360f || !normalized.isFinite()) 0f else normalized
    }

    fun sanitizeOverride(ov: AppOverride): AppOverride {
        return ov.copy(
            latitude = sanitizeLat(ov.latitude),
            longitude = sanitizeLng(ov.longitude),
            altitude = sanitizeAlt(ov.altitude)
        )
    }

    fun sanitizeConfig(cfg: MockConfig): MockConfig {
        return cfg.copy(
            latitude = sanitizeLat(cfg.latitude),
            longitude = sanitizeLng(cfg.longitude),
            altitude = sanitizeAlt(cfg.altitude),
            accuracy = sanitizeAccuracy(cfg.accuracy),
            speed = sanitizeSpeed(cfg.speed),
            bearing = sanitizeBearing(cfg.bearing),
            revision = cfg.revision.coerceAtLeast(0L),
            updatedAt = cfg.updatedAt.coerceAtLeast(0L),
            nlpBypassUntilMs = cfg.nlpBypassUntilMs.coerceAtLeast(0L),
            appOverrides = cfg.appOverrides.mapValues { (_, ov) -> sanitizeOverride(ov) }
        )
    }
}
