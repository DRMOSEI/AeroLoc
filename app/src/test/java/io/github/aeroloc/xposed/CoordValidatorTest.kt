package io.github.aeroloc.xposed

import io.github.aeroloc.xposed.data.ConfigKeys
import io.github.aeroloc.xposed.model.AppOverride
import io.github.aeroloc.xposed.model.CoordValidator
import io.github.aeroloc.xposed.model.MockConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoordValidatorTest {

    @Test
    fun parseFiniteDouble_rejectsNaNInfinityAndInvalidText() {
        assertNull(CoordValidator.parseFiniteDouble(null))
        assertNull(CoordValidator.parseFiniteDouble(""))
        assertNull(CoordValidator.parseFiniteDouble("   "))
        assertNull(CoordValidator.parseFiniteDouble("NaN"))
        assertNull(CoordValidator.parseFiniteDouble("Infinity"))
        assertNull(CoordValidator.parseFiniteDouble("-Infinity"))
        assertNull(CoordValidator.parseFiniteDouble("abc"))
        assertEquals(39.9042, CoordValidator.parseFiniteDouble(" 39.9042 ")!!, 1e-9)
    }

    @Test
    fun rangeValidators_rejectNonFiniteAndOutOfRangeValues() {
        assertTrue(CoordValidator.isValidLat(0.0))
        assertTrue(CoordValidator.isValidLat(-90.0))
        assertTrue(CoordValidator.isValidLat(90.0))
        assertFalse(CoordValidator.isValidLat(90.0001))
        assertFalse(CoordValidator.isValidLat(Double.NaN))
        assertFalse(CoordValidator.isValidLat(Double.POSITIVE_INFINITY))

        assertTrue(CoordValidator.isValidLng(-180.0))
        assertTrue(CoordValidator.isValidLng(180.0))
        assertFalse(CoordValidator.isValidLng(-180.1))
        assertFalse(CoordValidator.isValidLng(Double.NEGATIVE_INFINITY))

        assertTrue(CoordValidator.isValidAlt(-500.0))
        assertTrue(CoordValidator.isValidAlt(100_000.0))
        assertFalse(CoordValidator.isValidAlt(-500.1))
        assertFalse(CoordValidator.isValidAlt(100_000.1))
        assertFalse(CoordValidator.isValidAlt(Double.NaN))
    }

    @Test
    fun sanitizers_clampFiniteAndFallbackNonFinite() {
        assertEquals(90.0, CoordValidator.sanitizeLat(120.0), 1e-9)
        assertEquals(ConfigKeys.DEFAULT_LAT, CoordValidator.sanitizeLat(Double.NaN), 1e-9)
        assertEquals(-180.0, CoordValidator.sanitizeLng(-250.0), 1e-9)
        assertEquals(ConfigKeys.DEFAULT_LNG, CoordValidator.sanitizeLng(Double.POSITIVE_INFINITY), 1e-9)
        assertEquals(100_000.0, CoordValidator.sanitizeAlt(250_000.0), 1e-9)
        assertEquals(ConfigKeys.DEFAULT_ALT, CoordValidator.sanitizeAlt(Double.NEGATIVE_INFINITY), 1e-9)

        assertEquals(1.0f, CoordValidator.sanitizeAccuracy(0.1f), 1e-6f)
        assertEquals(ConfigKeys.DEFAULT_ACCURACY, CoordValidator.sanitizeAccuracy(Float.NaN), 1e-6f)
        assertEquals(0.0f, CoordValidator.sanitizeSpeed(-5f), 1e-6f)
        assertEquals(0.0f, CoordValidator.sanitizeSpeed(Float.POSITIVE_INFINITY), 1e-6f)
        assertEquals(350.0f, CoordValidator.sanitizeBearing(-10f), 1e-4f)
        assertEquals(0.0f, CoordValidator.sanitizeBearing(Float.NaN), 1e-6f)
    }

    @Test
    fun sanitizeConfig_sanitizesAllFieldsAndOverrides() {
        val dirty = MockConfig(
            revision = -5L,
            updatedAt = -10L,
            latitude = Double.NaN,
            longitude = 999.0,
            altitude = Double.POSITIVE_INFINITY,
            accuracy = Float.NaN,
            speed = -10f,
            bearing = 730f,
            appOverrides = mapOf(
                "com.example.a" to AppOverride("com.example.a", Double.NaN, -200.0, Double.NEGATIVE_INFINITY)
            )
        )
        val clean = CoordValidator.sanitizeConfig(dirty)
        assertEquals(0L, clean.revision)
        assertEquals(0L, clean.updatedAt)
        assertEquals(ConfigKeys.DEFAULT_LAT, clean.latitude, 1e-9)
        assertEquals(180.0, clean.longitude, 1e-9)
        assertEquals(ConfigKeys.DEFAULT_ALT, clean.altitude, 1e-9)
        assertEquals(ConfigKeys.DEFAULT_ACCURACY, clean.accuracy, 1e-6f)
        assertEquals(0.0f, clean.speed, 1e-6f)
        assertEquals(10.0f, clean.bearing, 1e-4f)

        val ov = clean.appOverrides["com.example.a"]
        assertNotNull(ov)
        assertEquals(ConfigKeys.DEFAULT_LAT, ov!!.latitude, 1e-9)
        assertEquals(-180.0, ov.longitude, 1e-9)
        assertEquals(ConfigKeys.DEFAULT_ALT, ov.altitude, 1e-9)
    }

    @Test
    fun appOverrideParse_rejectsInvalidCoordinates() {
        assertNull(AppOverride.parse("com.a", "NaN,116.4,50"))
        assertNull(AppOverride.parse("com.a", "95.0,116.4,50"))
        assertNull(AppOverride.parse("com.a", "39.9,116.4,Infinity"))
        assertNull(AppOverride.parse("com.a", "39.9,116.4,-9999"))
        val valid = AppOverride.parse("com.a", "39.9042,116.4074,45.0")
        assertNotNull(valid)
        assertEquals(39.9042, valid!!.latitude, 1e-9)
        assertEquals(116.4074, valid.longitude, 1e-9)
        assertEquals(45.0, valid.altitude, 1e-9)
    }
}
