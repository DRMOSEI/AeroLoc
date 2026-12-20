package io.github.aeroloc.xposed.model

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan

data class WorldPoint(val x: Double, val y: Double)

data class TileCoord(val z: Int, val x: Int, val y: Int)

/**
 * Pure-Kotlin tile map projection engine supporting:
 * - Standard Web Mercator (EPSG:3857) for AMap (XYZ), Tencent (TMS), and OpenStreetMap (XYZ)
 * - Baidu Clarke-1866 Ellipsoidal Mercator (BD09MC) for Baidu Map (BD-09)
 *
 * World coordinates are expressed in CSS pixels (256.0 CSS px per tile at integer zoom [z]).
 */
object MapProjection {
    const val TILE_SIZE = 256.0
    private const val MAX_LAT = 85.0511287798
    private const val BAIDU_R = 6378206.0
    private const val BAIDU_R_MINOR = 6356584.314245179
    private val BAIDU_E = sqrt(1.0 - (BAIDU_R_MINOR * BAIDU_R_MINOR) / (BAIDU_R * BAIDU_R))

    fun minZoom(provider: TileProvider): Int = when (provider) {
        TileProvider.BAIDU_STANDARD -> 3
        else -> 2
    }

    fun maxZoom(provider: TileProvider): Int = when (provider) {
        TileProvider.OSM_STANDARD -> 19
        TileProvider.AMAP_STANDARD -> 18
        TileProvider.TENCENT_STANDARD -> 18
        TileProvider.BAIDU_STANDARD -> 19
    }

    fun wgs84ToTileDatum(lat: Double, lng: Double, provider: TileProvider): LatLng = when {
        provider.usesBd09 -> CoordTransform.wgs84ToBd09(lat, lng)
        provider.usesGcj02 -> CoordTransform.wgs84ToGcj02(lat, lng)
        else -> LatLng(lat, lng)
    }

    fun tileDatumToWgs84(lat: Double, lng: Double, provider: TileProvider): LatLng = when {
        provider.usesBd09 -> CoordTransform.bd09ToWgs84(lat, lng)
        provider.usesGcj02 -> CoordTransform.gcj02ToWgs84(lat, lng)
        else -> LatLng(lat, lng)
    }

    fun latLngToWorldCss(lat: Double, lng: Double, zoom: Double, provider: TileProvider): WorldPoint {
        val clampedLat = lat.coerceIn(-MAX_LAT, MAX_LAT)
        return if (provider.usesBd09) {
            val phi = Math.toRadians(clampedLat)
            val lam = Math.toRadians(lng)
            val s = BAIDU_E * sin(phi)
            val mx = BAIDU_R * lam
            val my = BAIDU_R * ln(
                tan(PI / 4.0 + phi / 2.0) * ((1.0 - s) / (1.0 + s)).pow(BAIDU_E / 2.0)
            )
            val scale = 2.0.pow(zoom - 18.0)
            WorldPoint(mx * scale, -my * scale)
        } else {
            val worldSize = TILE_SIZE * 2.0.pow(zoom)
            val x = (lng + 180.0) / 360.0 * worldSize
            val sinLat = sin(Math.toRadians(clampedLat))
            val y = (0.5 - ln((1.0 + sinLat) / (1.0 - sinLat)) / (4.0 * PI)) * worldSize
            WorldPoint(x, y)
        }
    }

    fun worldCssToLatLng(wx: Double, wy: Double, zoom: Double, provider: TileProvider): LatLng {
        return if (provider.usesBd09) {
            val scale = 2.0.pow(zoom - 18.0)
            val mx = wx / scale
            val my = -wy / scale
            val lng = normalizeLng(Math.toDegrees(mx / BAIDU_R))
            val t = exp(-my / BAIDU_R)
            var phi = PI / 2.0 - 2.0 * atan(t)
            repeat(8) {
                val sinPhi = sin(phi)
                val nextPhi = PI / 2.0 - 2.0 * atan(
                    t * ((1.0 - BAIDU_E * sinPhi) / (1.0 + BAIDU_E * sinPhi)).pow(BAIDU_E / 2.0)
                )
                if (kotlin.math.abs(nextPhi - phi) < 1e-12) {
                    phi = nextPhi
                    return@repeat
                }
                phi = nextPhi
            }
            LatLng(Math.toDegrees(phi).coerceIn(-MAX_LAT, MAX_LAT), lng)
        } else {
            val worldSize = TILE_SIZE * 2.0.pow(zoom)
            val lng = normalizeLng(wx / worldSize * 360.0 - 180.0)
            val n = PI - 2.0 * PI * wy / worldSize
            val lat = Math.toDegrees(atan(sinh(n))).coerceIn(-MAX_LAT, MAX_LAT)
            LatLng(lat, lng)
        }
    }

    fun wgs84ToWorldCss(lat: Double, lng: Double, zoom: Double, provider: TileProvider): WorldPoint {
        val datumPt = wgs84ToTileDatum(lat, lng, provider)
        return latLngToWorldCss(datumPt.lat, datumPt.lng, zoom, provider)
    }

    fun worldCssToWgs84(wx: Double, wy: Double, zoom: Double, provider: TileProvider): LatLng {
        val datumPt = worldCssToLatLng(wx, wy, zoom, provider)
        return tileDatumToWgs84(datumPt.lat, datumPt.lng, provider)
    }

    fun tileCoordForWorldCss(wx: Double, wy: Double, tileZoom: Int): TileCoord {
        val tx = floor(wx / TILE_SIZE).toInt()
        val ty = floor(wy / TILE_SIZE).toInt()
        return TileCoord(tileZoom, tx, ty)
    }

    fun buildTileUrl(provider: TileProvider, z: Int, tx: Int, ty: Int): String? {
        return when (provider) {
            TileProvider.BAIDU_STANDARD -> {
                val sub = Math.floorMod(tx + ty, 4)
                val bx = formatBaiduIndex(tx)
                val by = formatBaiduIndex(-ty - 1)
                "https://maponline$sub.bdimg.com/onlinelabel/?qt=tile&x=$bx&y=$by&z=$z&styles=pl&scaler=1&p=1"
            }
            TileProvider.AMAP_STANDARD -> {
                val n = 1 shl z
                if (ty < 0 || ty >= n) return null
                val wx = Math.floorMod(tx, n)
                val sub = Math.floorMod(wx + ty, 4) + 1
                "https://webrd0$sub.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8&x=$wx&y=$ty&z=$z"
            }
            TileProvider.TENCENT_STANDARD -> {
                val n = 1 shl z
                if (ty < 0 || ty >= n) return null
                val wx = Math.floorMod(tx, n)
                val tmsY = (n - 1) - ty
                val sub = Math.floorMod(wx + tmsY, 4)
                "https://rt$sub.map.gtimg.com/tile?z=$z&x=$wx&y=$tmsY&type=vector&styleid=1"
            }
            TileProvider.OSM_STANDARD -> {
                val n = 1 shl z
                if (ty < 0 || ty >= n) return null
                val wx = Math.floorMod(tx, n)
                "https://tile.openstreetmap.org/$z/$wx/$ty.png"
            }
        }
    }

    fun attributionFor(provider: TileProvider): String = when (provider) {
        TileProvider.OSM_STANDARD -> "© OpenStreetMap contributors"
        TileProvider.AMAP_STANDARD -> "© AutoNavi / 高德地图"
        TileProvider.TENCENT_STANDARD -> "© 腾讯地图"
        TileProvider.BAIDU_STANDARD -> "© 百度地图"
    }

    private fun formatBaiduIndex(index: Int): String =
        if (index < 0) "M${-index}" else index.toString()

    private fun normalizeLng(rawLng: Double): Double {
        if (!rawLng.isFinite()) return 0.0
        var lng = ((rawLng + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
        if (lng == -180.0 && rawLng > 0.0) lng = 180.0
        return lng
    }
}
