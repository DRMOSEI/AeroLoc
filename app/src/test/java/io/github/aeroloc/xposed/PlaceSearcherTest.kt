package io.github.aeroloc.xposed

import io.github.aeroloc.xposed.model.CoordTransform
import io.github.aeroloc.xposed.model.PlaceSearchResult
import io.github.aeroloc.xposed.model.PlaceSearcher
import io.github.aeroloc.xposed.model.SearchProvider
import io.github.aeroloc.xposed.model.SearchSource
import io.github.aeroloc.xposed.model.TileProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaceSearcherTest {

    @Test
    fun resolveSource_prefersTileProviderThenDefaultFallback() {
        assertEquals(
            SearchSource.AMAP,
            PlaceSearcher.resolveSource(
                TileProvider.AMAP_STANDARD,
                SearchProvider.TENCENT,
                amapKey = "amap-key",
                tencentKey = "tencent-key"
            )
        )
        assertEquals(
            SearchSource.TENCENT,
            PlaceSearcher.resolveSource(
                TileProvider.AMAP_STANDARD,
                SearchProvider.TENCENT,
                amapKey = "",
                tencentKey = "tencent-key"
            )
        )
        assertEquals(
            SearchSource.NOMINATIM,
            PlaceSearcher.resolveSource(
                TileProvider.OSM_STANDARD,
                SearchProvider.TENCENT,
                amapKey = "amap-key",
                tencentKey = "tencent-key"
            )
        )
        // Baidu tile source prefers Baidu search when configured, else falls back to default/other configured key.
        assertEquals(
            SearchSource.BAIDU,
            PlaceSearcher.resolveSource(
                TileProvider.BAIDU_STANDARD,
                SearchProvider.TENCENT,
                amapKey = "amap-key",
                tencentKey = "tencent-key",
                baiduKey = "baidu-ak"
            )
        )
        assertEquals(
            SearchSource.TENCENT,
            PlaceSearcher.resolveSource(
                TileProvider.BAIDU_STANDARD,
                SearchProvider.TENCENT,
                amapKey = "amap-key",
                tencentKey = "tencent-key",
                baiduKey = ""
            )
        )
        // Only configuring Baidu key falls back to Baidu automatically even when on another map tile source.
        assertEquals(
            SearchSource.BAIDU,
            PlaceSearcher.resolveSource(
                TileProvider.AMAP_STANDARD,
                SearchProvider.TENCENT,
                amapKey = "",
                tencentKey = "",
                baiduKey = "baidu-ak"
            )
        )
        // Missing all three keys automatically falls back to free OpenStreetMap Nominatim regardless of map tile.
        assertEquals(
            SearchSource.NOMINATIM,
            PlaceSearcher.resolveSource(
                TileProvider.AMAP_STANDARD,
                SearchProvider.TENCENT,
                amapKey = "",
                tencentKey = "",
                baiduKey = ""
            )
        )
        assertEquals(
            SearchSource.NOMINATIM,
            PlaceSearcher.resolveSource(
                TileProvider.TENCENT_STANDARD,
                SearchProvider.AMAP,
                amapKey = "   ",
                tencentKey = "",
                baiduKey = ""
            )
        )
        assertEquals(
            SearchSource.NOMINATIM,
            PlaceSearcher.resolveSource(
                TileProvider.BAIDU_STANDARD,
                SearchProvider.BAIDU,
                amapKey = "",
                tencentKey = "",
                baiduKey = ""
            )
        )
    }

    @Test
    fun missingKeyMessage_onlyReportsMissingKey() {
        assertEquals(null, PlaceSearcher.missingKeyMessage(SearchSource.TENCENT, "", "tencent-key"))
        assertEquals(null, PlaceSearcher.missingKeyMessage(SearchSource.AMAP, "amap-key", ""))
        assertEquals(null, PlaceSearcher.missingKeyMessage(SearchSource.BAIDU, "", "", "baidu-ak"))
        assertEquals(null, PlaceSearcher.missingKeyMessage(SearchSource.NOMINATIM, "", ""))
        assertTrue(PlaceSearcher.missingKeyMessage(SearchSource.TENCENT, "amap-key", "").orEmpty().contains("腾讯"))
        assertTrue(PlaceSearcher.missingKeyMessage(SearchSource.AMAP, "", "tencent-key").orEmpty().contains("高德"))
        assertTrue(PlaceSearcher.missingKeyMessage(SearchSource.BAIDU, "amap-key", "tencent-key", "").orEmpty().contains("百度"))
    }

    @Test
    fun parseTencentResponse_convertsGcj02ToWgs84() {
        val json = """
            {"status":0,"message":"Success","data":[
              {"title":"天安门","address":"北京市东城区","location":{"lat":39.908722,"lng":116.397499}}
            ]}
        """.trimIndent()
        val result = PlaceSearcher.parseTencentSearchResponse(json)
        assertTrue(result is PlaceSearchResult.Success)
        val item = (result as PlaceSearchResult.Success).items.single()
        val expected = CoordTransform.gcj02ToWgs84(39.908722, 116.397499)
        assertEquals(expected.lat, item.lat, 1e-9)
        assertEquals(expected.lng, item.lng, 1e-9)
        assertTrue(item.displayName.contains("天安门"))
    }

    @Test
    fun parseAmapResponse_parsesAndConvertsGcj02ToWgs84() {
        val json = """
            {"status":"1","info":"OK","pois":[
              {"name":"故宫","address":"北京市东城区景山前街4号","location":"116.397026,39.918058"}
            ]}
        """.trimIndent()
        val result = PlaceSearcher.parseAmapSearchResponse(json)
        assertTrue(result is PlaceSearchResult.Success)
        val item = (result as PlaceSearchResult.Success).items.single()
        val expected = CoordTransform.gcj02ToWgs84(39.918058, 116.397026)
        assertEquals(expected.lat, item.lat, 1e-9)
        assertEquals(expected.lng, item.lng, 1e-9)
    }

    @Test
    fun parseBaiduResponse_parsesAndConvertsBd09ToWgs84() {
        val json = """
            {"status":0,"message":"ok","results":[
              {"name":"北京市","num":128},
              {"name":"天安门","location":{"lat":39.915119,"lng":116.403963},"address":"北京市东城区长安街","province":"北京市","city":"北京市","area":"东城区"}
            ]}
        """.trimIndent()
        val result = PlaceSearcher.parseBaiduSearchResponse(json)
        assertTrue(result is PlaceSearchResult.Success)
        val item = (result as PlaceSearchResult.Success).items.single()
        val expected = CoordTransform.bd09ToWgs84(39.915119, 116.403963)
        assertEquals(expected.lat, item.lat, 1e-9)
        assertEquals(expected.lng, item.lng, 1e-9)
        assertTrue(item.displayName.contains("天安门"))
        assertTrue(item.displayName.contains("北京市东城区长安街"))
    }

    @Test
    fun parseErrors_returnReadableMessages() {
        val tencent = PlaceSearcher.parseTencentSearchResponse("""{"status":110,"message":"bad key"}""")
        assertTrue(tencent is PlaceSearchResult.Error)
        assertTrue((tencent as PlaceSearchResult.Error).message.contains("Key"))

        val amap = PlaceSearcher.parseAmapSearchResponse("""{"status":"0","info":"INVALID_USER_KEY"}""")
        assertTrue(amap is PlaceSearchResult.Error)
        assertTrue((amap as PlaceSearchResult.Error).message.contains("Key"))

        val baiduInvalid = PlaceSearcher.parseBaiduSearchResponse("""{"status":5,"message":"AK不存在或者非法"}""")
        assertTrue(baiduInvalid is PlaceSearchResult.Error)
        assertTrue((baiduInvalid as PlaceSearchResult.Error).message.contains("Key"))

        val baiduIp = PlaceSearcher.parseBaiduSearchResponse("""{"status":210,"message":"APP IP校验失败"}""")
        assertTrue(baiduIp is PlaceSearchResult.Error)
        assertTrue((baiduIp as PlaceSearchResult.Error).message.contains("0.0.0.0/0"))
    }

    @Test
    fun buildSearchUrls_includeExpectedEndpointsAndEncodedQuery() {
        val tencent = PlaceSearcher.buildTencentSearchUrl("咖啡", "k", 39.9042, 116.4074)
        assertTrue(tencent.startsWith("https://apis.map.qq.com/ws/place/v1/search?"))
        assertTrue(tencent.contains("keyword=%E5%92%96%E5%95%A1"))
        assertTrue(tencent.contains("boundary=nearby"))

        val amap = PlaceSearcher.buildAmapSearchUrl("咖啡", "k", 39.9042, 116.4074)
        assertTrue(amap.startsWith("https://restapi.amap.com/v3/place/text?"))
        assertTrue(amap.contains("keywords=%E5%92%96%E5%95%A1"))

        val baidu = PlaceSearcher.buildBaiduSearchUrl("咖啡", "ak-test", 39.9042, 116.4074)
        assertTrue(baidu.startsWith("https://api.map.baidu.com/place/v2/search?"))
        assertTrue(baidu.contains("query=%E5%92%96%E5%95%A1"))
        assertTrue(baidu.contains("region=%E5%85%A8%E5%9B%BD"))
        assertTrue(baidu.contains("ak=ak-test"))

        val baiduNearby = PlaceSearcher.buildBaiduNearbySearchUrl("咖啡", "ak-test", 39.9042, 116.4074)
        assertTrue(baiduNearby.startsWith("https://api.map.baidu.com/place/v2/search?"))
        assertTrue(baiduNearby.contains("coord_type=1"))
        assertTrue(baiduNearby.contains("ak=ak-test"))
    }
}
