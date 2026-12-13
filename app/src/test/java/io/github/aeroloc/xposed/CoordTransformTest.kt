package io.github.aeroloc.xposed

import io.github.aeroloc.xposed.model.CoordTransform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoordTransformTest {

    @Test
    fun outOfChina_detectsDomesticAndForeignCoordinates() {
        assertFalse(CoordTransform.outOfChina(39.9042, 116.4074)) // Beijing
        assertFalse(CoordTransform.outOfChina(31.2397, 121.4998)) // Shanghai
        assertTrue(CoordTransform.outOfChina(35.6586, 139.7454))  // Tokyo
        assertTrue(CoordTransform.outOfChina(37.7749, -122.4194)) // San Francisco
    }

    @Test
    fun wgs84AndGcj02_roundTripWithinSubMeterAccuracyInChina() {
        val testPoints = listOf(
            39.904200 to 116.407400, // Beijing
            31.239700 to 121.499800, // Shanghai
            22.543099 to 114.057868  // Shenzhen
        )
        for ((lat, lng) in testPoints) {
            val gcj = CoordTransform.wgs84ToGcj02(lat, lng)
            assertTrue("GCJ-02 offset expected in China", gcj.lat != lat || gcj.lng != lng)
            val roundTrip = CoordTransform.gcj02ToWgs84(gcj.lat, gcj.lng)
            val errMeters = CoordTransform.haversineMeters(lat, lng, roundTrip.lat, roundTrip.lng)
            assertTrue("Round-trip error should be < 0.1m, was $errMeters", errMeters < 0.1)
        }
    }

    @Test
    fun wgs84AndGcj02_identityOutsideChina() {
        val lat = 35.658581
        val lng = 139.745433
        val gcj = CoordTransform.wgs84ToGcj02(lat, lng)
        assertEquals(lat, gcj.lat, 1e-12)
        assertEquals(lng, gcj.lng, 1e-12)

        val wgs = CoordTransform.gcj02ToWgs84(lat, lng)
        assertEquals(lat, wgs.lat, 1e-12)
        assertEquals(lng, wgs.lng, 1e-12)
    }

    @Test
    fun haversineBearingAndDestination_areConsistent() {
        val startLat = 39.9042
        val startLng = 116.4074
        val bearing = 45.0
        val distance = 1500.0

        val dest = CoordTransform.destinationPoint(startLat, startLng, bearing, distance)
        val measuredDist = CoordTransform.haversineMeters(startLat, startLng, dest.lat, dest.lng)
        val measuredBearing = CoordTransform.bearingDegrees(startLat, startLng, dest.lat, dest.lng)

        assertEquals(distance, measuredDist, 1.0)
        assertEquals(bearing.toFloat(), measuredBearing, 0.2f)
    }

    @Test
    fun destinationPoint_zeroDistanceReturnsOrigin_andWrapsAntimeridian() {
        val same = CoordTransform.destinationPoint(35.0, 139.0, 90.0, 0.0)
        assertEquals(35.0, same.lat, 1e-12)
        assertEquals(139.0, same.lng, 1e-12)

        val wrapped = CoordTransform.destinationPoint(0.0, 179.99, 90.0, 5000.0)
        assertTrue("Expected wrapped negative longitude across antimeridian, got ${wrapped.lng}", wrapped.lng < -179.0)
        assertTrue(wrapped.lng in -180.0..180.0)
    }
}
