package io.github.aeroloc.xposed.model

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class LatLng(val lat: Double, val lng: Double)

object CoordTransform {
    private const val EARTH_RADIUS_M = 6371008.8
    private const val A = 6378245.0
    private const val EE = 0.00669342162296594323
    private const val X_PI = PI * 3000.0 / 180.0

    fun outOfChina(lat: Double, lng: Double): Boolean {
        return lng < 72.004 || lng > 137.8347 || lat < 0.8293 || lat > 55.8271
    }

    private fun transformLat(x: Double, y: Double): Double {
        var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(y * PI) + 40.0 * sin(y / 3.0 * PI)) * 2.0 / 3.0
        ret += (160.0 * sin(y / 12.0 * PI) + 320.0 * sin(y * PI / 30.0)) * 2.0 / 3.0
        return ret
    }

    private fun transformLng(x: Double, y: Double): Double {
        var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(x * PI) + 40.0 * sin(x / 3.0 * PI)) * 2.0 / 3.0
        ret += (150.0 * sin(x / 12.0 * PI) + 300.0 * sin(x / 30.0 * PI)) * 2.0 / 3.0
        return ret
    }

    fun wgs84ToGcj02(lat: Double, lng: Double): LatLng {
        if (outOfChina(lat, lng)) return LatLng(lat, lng)
        var dLat = transformLat(lng - 105.0, lat - 35.0)
        var dLng = transformLng(lng - 105.0, lat - 35.0)
        val radLat = lat / 180.0 * PI
        var magic = sin(radLat)
        magic = 1.0 - EE * magic * magic
        val sqrtMagic = sqrt(magic)
        dLat = (dLat * 180.0) / ((A * (1.0 - EE)) / (magic * sqrtMagic) * PI)
        dLng = (dLng * 180.0) / (A / sqrtMagic * cos(radLat) * PI)
        return LatLng(lat + dLat, lng + dLng)
    }

    /**
     * Iterative high-precision inverse transform from GCJ-02 to WGS-84 (< 0.1m error).
     */
    fun gcj02ToWgs84(gcjLat: Double, gcjLng: Double): LatLng {
        if (outOfChina(gcjLat, gcjLng)) return LatLng(gcjLat, gcjLng)
        var wgsLat = gcjLat
        var wgsLng = gcjLng
        repeat(6) {
            val projected = wgs84ToGcj02(wgsLat, wgsLng)
            val dLat = projected.lat - gcjLat
            val dLng = projected.lng - gcjLng
            wgsLat -= dLat
            wgsLng -= dLng
            if (abs(dLat) < 1e-9 && abs(dLng) < 1e-9) return LatLng(wgsLat, wgsLng)
        }
        return LatLng(wgsLat, wgsLng)
    }

    /**
     * Converts GCJ-02 (Mars) coordinates to Baidu BD-09 coordinates.
     */
    fun gcj02ToBd09(gcjLat: Double, gcjLng: Double): LatLng {
        if (outOfChina(gcjLat, gcjLng)) return LatLng(gcjLat, gcjLng)
        val z = sqrt(gcjLng * gcjLng + gcjLat * gcjLat) + 0.00002 * sin(gcjLat * X_PI)
        val theta = atan2(gcjLat, gcjLng) + 0.000003 * cos(gcjLng * X_PI)
        val bdLng = z * cos(theta) + 0.0065
        val bdLat = z * sin(theta) + 0.006
        return LatLng(bdLat, bdLng)
    }

    /**
     * Iterative high-precision inverse transform from Baidu BD-09 to GCJ-02 (< 0.01m error).
     */
    fun bd09ToGcj02(bdLat: Double, bdLng: Double): LatLng {
        if (outOfChina(bdLat - 0.006, bdLng - 0.0065)) return LatLng(bdLat, bdLng)
        val x = bdLng - 0.0065
        val y = bdLat - 0.006
        val z = sqrt(x * x + y * y) - 0.00002 * sin(y * X_PI)
        val theta = atan2(y, x) - 0.000003 * cos(x * X_PI)
        var gcjLng = z * cos(theta)
        var gcjLat = z * sin(theta)
        repeat(4) {
            val projected = gcj02ToBd09(gcjLat, gcjLng)
            val dLat = projected.lat - bdLat
            val dLng = projected.lng - bdLng
            gcjLat -= dLat
            gcjLng -= dLng
            if (abs(dLat) < 1e-10 && abs(dLng) < 1e-10) return LatLng(gcjLat, gcjLng)
        }
        return LatLng(gcjLat, gcjLng)
    }

    fun wgs84ToBd09(lat: Double, lng: Double): LatLng {
        if (outOfChina(lat, lng)) return LatLng(lat, lng)
        val gcj = wgs84ToGcj02(lat, lng)
        return gcj02ToBd09(gcj.lat, gcj.lng)
    }

    fun bd09ToWgs84(bdLat: Double, bdLng: Double): LatLng {
        if (outOfChina(bdLat - 0.006, bdLng - 0.0065)) return LatLng(bdLat, bdLng)
        val gcj = bd09ToGcj02(bdLat, bdLng)
        return gcj02ToWgs84(gcj.lat, gcj.lng)
    }

    /**
     * Haversine great-circle distance in meters between two WGS-84 coordinates.
     */
    fun haversineMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val h = sin(dLat / 2.0).pow(2) + cos(rLat1) * cos(rLat2) * sin(dLng / 2.0).pow(2)
        return 2.0 * EARTH_RADIUS_M * asin(sqrt(h.coerceIn(0.0, 1.0)))
    }

    /**
     * Forward azimuth bearing in degrees [0, 360) from point 1 to point 2.
     */
    fun bearingDegrees(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Float {
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val dLng = Math.toRadians(lng2 - lng1)
        val y = sin(dLng) * cos(rLat2)
        val x = cos(rLat1) * sin(rLat2) - sin(rLat1) * cos(rLat2) * cos(dLng)
        val deg = (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
        return deg.toFloat()
    }

    /**
     * Computes destination WGS-84 coordinate given start point, bearing (degrees), and distance (meters).
     */
    fun destinationPoint(lat: Double, lng: Double, bearingDeg: Double, distanceMeters: Double): LatLng {
        if (distanceMeters <= 0.0) return LatLng(lat, lng)
        val angularDist = distanceMeters / EARTH_RADIUS_M
        val bearingRad = Math.toRadians(bearingDeg)
        val rLat1 = Math.toRadians(lat)
        val rLng1 = Math.toRadians(lng)

        val rLat2 = asin(
            (sin(rLat1) * cos(angularDist) + cos(rLat1) * sin(angularDist) * cos(bearingRad))
                .coerceIn(-1.0, 1.0)
        )
        val rLng2 = rLng1 + atan2(
            sin(bearingRad) * sin(angularDist) * cos(rLat1),
            cos(angularDist) - sin(rLat1) * sin(rLat2)
        )
        return LatLng(
            lat = Math.toDegrees(rLat2).coerceIn(-89.9999, 89.9999),
            lng = ((Math.toDegrees(rLng2) + 540.0) % 360.0) - 180.0
        )
    }
}
