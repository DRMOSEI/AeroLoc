package io.github.aeroloc.xposed

import io.github.aeroloc.xposed.model.CoordTransform
import io.github.aeroloc.xposed.model.MapProjection
import io.github.aeroloc.xposed.model.TileProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MapProjectionTest {

    @Test
    fun roundTrip_allTileProviders_withinSubMeterAccuracy() {
        val points = listOf(
            39.904200 to 116.407400,  // Beijing (domestic)
            35.459551 to 139.624729,  // Yokohama (overseas north)
            -33.856800 to 151.215300, // Sydney (overseas south)
            37.774900 to -122.419400  // San Francisco (overseas west)
        )
        for (provider in TileProvider.entries) {
            for ((lat, lng) in points) {
                val world = MapProjection.wgs84ToWorldCss(lat, lng, 14.0, provider)
                val back = MapProjection.worldCssToWgs84(world.x, world.y, 14.0, provider)
                val errMeters = CoordTransform.haversineMeters(lat, lng, back.lat, back.lng)
                assertTrue(
                    "Round-trip error too large for $provider at ($lat,$lng): $errMeters m",
                    errMeters < 0.2
                )
            }
        }
    }

    @Test
    fun baiduProjection_matchesVerifiedTiananmenAndSydneyTiles() {
        // Tiananmen BD-09 (39.915119, 116.403963) at z=14 -> tile (3163, 1178)
        val beijingWorld = MapProjection.latLngToWorldCss(39.915119, 116.403963, 14.0, TileProvider.BAIDU_STANDARD)
        val beijingTile = MapProjection.tileCoordForWorldCss(beijingWorld.x, beijingWorld.y, 14)
        val beijingUrl = MapProjection.buildTileUrl(TileProvider.BAIDU_STANDARD, 14, beijingTile.x, beijingTile.y)
        assertNotNull(beijingUrl)
        assertTrue(beijingUrl!!.contains("x=3163&y=1178&z=14"))

        // Sydney Opera House (-33.8568, 151.2153) at z=11 -> baidu (513, -122 -> M122)
        val sydneyWorld = MapProjection.latLngToWorldCss(-33.8568, 151.2153, 11.0, TileProvider.BAIDU_STANDARD)
        val sydneyTile = MapProjection.tileCoordForWorldCss(sydneyWorld.x, sydneyWorld.y, 11)
        val sydneyUrl = MapProjection.buildTileUrl(TileProvider.BAIDU_STANDARD, 11, sydneyTile.x, sydneyTile.y)
        assertNotNull(sydneyUrl)
        assertTrue(sydneyUrl!!.contains("x=513&y=M122&z=11"))
    }

    @Test
    fun webMercatorTileUrls_handleTmsFlipAndOutOfBoundsY() {
        val amap = MapProjection.buildTileUrl(TileProvider.AMAP_STANDARD, 13, 6744, 3102)
        assertTrue(amap!!.contains("x=6744&y=3102&z=13"))

        // Tencent uses TMS y = (2^13 - 1) - 3102 = 8191 - 3102 = 5089
        val tencent = MapProjection.buildTileUrl(TileProvider.TENCENT_STANDARD, 13, 6744, 3102)
        assertTrue(tencent!!.contains("z=13&x=6744&y=5089"))

        val osm = MapProjection.buildTileUrl(TileProvider.OSM_STANDARD, 13, 6744, 3102)
        assertEquals("https://tile.openstreetmap.org/13/6744/3102.png", osm)

        assertNull(MapProjection.buildTileUrl(TileProvider.AMAP_STANDARD, 13, 6744, -1))
        assertNull(MapProjection.buildTileUrl(TileProvider.TENCENT_STANDARD, 13, 6744, 8192))
        assertNull(MapProjection.buildTileUrl(TileProvider.OSM_STANDARD, 13, 6744, 8192))
    }
}
