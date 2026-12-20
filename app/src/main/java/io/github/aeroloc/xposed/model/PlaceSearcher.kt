package io.github.aeroloc.xposed.model

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class SearchSource(val label: String) {
    TENCENT("腾讯地图"),
    AMAP("高德地图"),
    BAIDU("百度地图"),
    NOMINATIM("OpenStreetMap")
}

data class PlaceSearchItem(
    val displayName: String,
    val address: String,
    val lat: Double,
    val lng: Double
)

sealed interface PlaceSearchResult {
    data class Success(val items: List<PlaceSearchItem>) : PlaceSearchResult
    data class Error(val message: String) : PlaceSearchResult
}

/**
 * Unified place search backed by Tencent / AMap / Baidu WebService APIs or OSM Nominatim.
 * Tencent and AMap return GCJ-02 coordinates; Baidu returns BD-09 coordinates — all converted to WGS-84 for AeroLoc injection.
 */
object PlaceSearcher {
    private const val USER_AGENT = "AeroLoc/1.0 (Android Location Tool)"
    private const val MIN_REQUEST_INTERVAL_MS = 1100L
    private val lastRequestMs = AtomicLong(0L)

    fun resolveSource(
        tileProvider: TileProvider,
        defaultProvider: SearchProvider,
        amapKey: String,
        tencentKey: String,
        baiduKey: String = ""
    ): SearchSource {
        if (tileProvider == TileProvider.OSM_STANDARD) return SearchSource.NOMINATIM
        val tilePreferred = when (tileProvider) {
            TileProvider.AMAP_STANDARD -> SearchProvider.AMAP
            TileProvider.TENCENT_STANDARD -> SearchProvider.TENCENT
            TileProvider.BAIDU_STANDARD -> SearchProvider.BAIDU
            TileProvider.OSM_STANDARD -> return SearchSource.NOMINATIM
        }
        if (keyFor(tilePreferred, amapKey, tencentKey, baiduKey).isNotBlank()) {
            return tilePreferred.toSource()
        }
        // No dedicated key for this map source: fall back to the configured default search provider, or any other configured key.
        if (keyFor(defaultProvider, amapKey, tencentKey, baiduKey).isNotBlank()) {
            return defaultProvider.toSource()
        }
        SearchProvider.entries.firstOrNull {
            keyFor(it, amapKey, tencentKey, baiduKey).isNotBlank()
        }?.let { return it.toSource() }
        // None of the custom keys (AMap / Tencent / Baidu) are configured: automatically fall back to free OSM Nominatim.
        return SearchSource.NOMINATIM
    }

    fun keyFor(
        provider: SearchProvider,
        amapKey: String,
        tencentKey: String,
        baiduKey: String = ""
    ): String {
        return when (provider) {
            SearchProvider.AMAP -> amapKey.trim()
            SearchProvider.TENCENT -> tencentKey.trim()
            SearchProvider.BAIDU -> baiduKey.trim()
        }
    }

    fun missingKeyMessage(
        source: SearchSource,
        amapKey: String,
        tencentKey: String,
        baiduKey: String = ""
    ): String? {
        val hasKey = when (source) {
            SearchSource.AMAP -> amapKey.isNotBlank()
            SearchSource.TENCENT -> tencentKey.isNotBlank()
            SearchSource.BAIDU -> baiduKey.isNotBlank()
            SearchSource.NOMINATIM -> true
        }
        if (hasKey) return null
        return when (source) {
            SearchSource.AMAP -> "请先在「引擎」页填写高德地图 Key 后再搜索"
            SearchSource.TENCENT -> "请先在「引擎」页填写腾讯地图 Key 后再搜索"
            SearchSource.BAIDU -> "请先在「引擎」页填写百度地图 Key 后再搜索"
            SearchSource.NOMINATIM -> null
        }
    }

    private fun SearchProvider.toSource(): SearchSource = when (this) {
        SearchProvider.AMAP -> SearchSource.AMAP
        SearchProvider.TENCENT -> SearchSource.TENCENT
        SearchProvider.BAIDU -> SearchSource.BAIDU
    }

    fun buildTencentSearchUrl(query: String, key: String, nearLat: Double, nearLng: Double): String {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val safeLat = CoordValidator.sanitizeLat(nearLat)
        val safeLng = CoordValidator.sanitizeLng(nearLng)
        val boundary = URLEncoder.encode(
            String.format(Locale.US, "nearby(%.6f,%.6f,1000,1)", safeLat, safeLng),
            "UTF-8"
        )
        val encodedKey = URLEncoder.encode(key.trim(), "UTF-8")
        return "https://apis.map.qq.com/ws/place/v1/search?keyword=$q&boundary=$boundary" +
            "&page_size=6&page_index=1&orderby=_distance&key=$encodedKey"
    }

    fun buildAmapSearchUrl(query: String, key: String, nearLat: Double, nearLng: Double): String {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val safeLat = CoordValidator.sanitizeLat(nearLat)
        val safeLng = CoordValidator.sanitizeLng(nearLng)
        val location = URLEncoder.encode(String.format(Locale.US, "%.6f,%.6f", safeLng, safeLat), "UTF-8")
        val encodedKey = URLEncoder.encode(key.trim(), "UTF-8")
        return "https://restapi.amap.com/v3/place/text?keywords=$q&location=$location" +
            "&offset=6&page=1&extensions=base&key=$encodedKey"
    }

    fun buildBaiduSearchUrl(query: String, key: String, nearLat: Double, nearLng: Double): String {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val region = URLEncoder.encode("全国", "UTF-8")
        val encodedKey = URLEncoder.encode(key.trim(), "UTF-8")
        return "https://api.map.baidu.com/place/v2/search?query=$q&region=$region&city_limit=false" +
            "&output=json&page_size=6&page_num=0&ret_coordtype=bd09ll&ak=$encodedKey"
    }

    fun buildBaiduNearbySearchUrl(query: String, key: String, nearLat: Double, nearLng: Double): String {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val safeLat = CoordValidator.sanitizeLat(nearLat)
        val safeLng = CoordValidator.sanitizeLng(nearLng)
        val location = URLEncoder.encode(String.format(Locale.US, "%.6f,%.6f", safeLat, safeLng), "UTF-8")
        val encodedKey = URLEncoder.encode(key.trim(), "UTF-8")
        return "https://api.map.baidu.com/place/v2/search?query=$q&location=$location" +
            "&radius=5000&radius_limit=false&coord_type=1&ret_coordtype=bd09ll" +
            "&output=json&page_size=6&page_num=0&ak=$encodedKey"
    }

    fun buildNominatimUrl(query: String): String {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        return "https://nominatim.openstreetmap.org/search?format=json&limit=6&q=$q"
    }

    fun parseTencentSearchResponse(text: String): PlaceSearchResult {
        return runCatching {
            val obj = JSONObject(text)
            val status = obj.optInt("status", -1)
            if (status != 0) {
                val msg = obj.optString("message", "")
                return@runCatching PlaceSearchResult.Error(tencentError(status, msg))
            }
            val arr = obj.optJSONArray("data") ?: JSONArray()
            val items = mutableListOf<PlaceSearchItem>()
            for (i in 0 until arr.length()) {
                val poi = arr.optJSONObject(i) ?: continue
                val loc = poi.optJSONObject("location") ?: continue
                val lat = CoordValidator.parseFiniteDouble(loc.optString("lat")) ?: continue
                val lng = CoordValidator.parseFiniteDouble(loc.optString("lng")) ?: continue
                if (!CoordValidator.isValidLat(lat) || !CoordValidator.isValidLng(lng)) continue
                val title = poi.optString("title", "").trim()
                val address = poi.optString("address", "").trim()
                val display = when {
                    title.isBlank() -> address
                    address.isBlank() || title.contains(address) -> title
                    else -> "$title · $address"
                }.ifBlank { String.format(Locale.US, "%.6f, %.6f", lat, lng) }
                val wgs = CoordTransform.gcj02ToWgs84(lat, lng)
                if (!CoordValidator.isValidLat(wgs.lat) || !CoordValidator.isValidLng(wgs.lng)) continue
                items.add(PlaceSearchItem(display, address, wgs.lat, wgs.lng))
            }
            PlaceSearchResult.Success(items)
        }.getOrElse { err ->
            PlaceSearchResult.Error("腾讯搜索响应解析失败: ${err.message ?: "未知错误"}")
        }
    }

    fun parseAmapSearchResponse(text: String): PlaceSearchResult {
        return runCatching {
            val obj = JSONObject(text)
            val status = obj.optString("status", "0")
            if (status != "1") {
                val info = obj.optString("info", "")
                return@runCatching PlaceSearchResult.Error(amapError(info))
            }
            val arr = obj.optJSONArray("pois") ?: JSONArray()
            val items = mutableListOf<PlaceSearchItem>()
            for (i in 0 until arr.length()) {
                val poi = arr.optJSONObject(i) ?: continue
                val location = poi.optString("location", "")
                val parts = location.split(",")
                if (parts.size < 2) continue
                val lng = CoordValidator.parseFiniteDouble(parts[0]) ?: continue
                val lat = CoordValidator.parseFiniteDouble(parts[1]) ?: continue
                if (!CoordValidator.isValidLat(lat) || !CoordValidator.isValidLng(lng)) continue
                val title = poi.optString("name", "").trim()
                val address = poi.optString("address", "").trim()
                val display = when {
                    title.isBlank() -> address
                    address.isBlank() || address == "[]" || title.contains(address) -> title
                    else -> "$title · $address"
                }.ifBlank { String.format(Locale.US, "%.6f, %.6f", lat, lng) }
                val wgs = CoordTransform.gcj02ToWgs84(lat, lng)
                if (!CoordValidator.isValidLat(wgs.lat) || !CoordValidator.isValidLng(wgs.lng)) continue
                items.add(PlaceSearchItem(display, address, wgs.lat, wgs.lng))
            }
            PlaceSearchResult.Success(items)
        }.getOrElse { err ->
            PlaceSearchResult.Error("高德搜索响应解析失败: ${err.message ?: "未知错误"}")
        }
    }

    fun parseBaiduSearchResponse(text: String): PlaceSearchResult {
        return runCatching {
            val obj = JSONObject(text)
            val status = obj.optInt("status", -1)
            if (status != 0) {
                val msg = obj.optString("message", "")
                return@runCatching PlaceSearchResult.Error(baiduError(status, msg))
            }
            val arr = obj.optJSONArray("results") ?: JSONArray()
            val items = mutableListOf<PlaceSearchItem>()
            for (i in 0 until arr.length()) {
                val poi = arr.optJSONObject(i) ?: continue
                val loc = poi.optJSONObject("location") ?: continue
                val lat = CoordValidator.parseFiniteDouble(loc.optString("lat")) ?: continue
                val lng = CoordValidator.parseFiniteDouble(loc.optString("lng")) ?: continue
                if (!CoordValidator.isValidLat(lat) || !CoordValidator.isValidLng(lng)) continue
                val title = poi.optString("name", "").trim()
                val rawAddress = poi.optString("address", "").trim()
                val regionFallback = listOf(
                    poi.optString("province", "").trim(),
                    poi.optString("city", "").trim(),
                    poi.optString("area", "").trim()
                ).filter { it.isNotBlank() }.distinct().joinToString("")
                val address = rawAddress.ifBlank { regionFallback }
                val display = when {
                    title.isBlank() -> address
                    address.isBlank() || title.contains(address) -> title
                    else -> "$title · $address"
                }.ifBlank { String.format(Locale.US, "%.6f, %.6f", lat, lng) }
                val wgs = CoordTransform.bd09ToWgs84(lat, lng)
                if (!CoordValidator.isValidLat(wgs.lat) || !CoordValidator.isValidLng(wgs.lng)) continue
                items.add(PlaceSearchItem(display, address, wgs.lat, wgs.lng))
            }
            PlaceSearchResult.Success(items)
        }.getOrElse { err ->
            PlaceSearchResult.Error("百度搜索响应解析失败: ${err.message ?: "未知错误"}")
        }
    }

    private fun isBaiduCityListOnly(body: String): Boolean {
        return runCatching {
            val obj = JSONObject(body)
            if (obj.optInt("status", -1) != 0) return@runCatching false
            if (obj.optString("result_type", "") == "city_type") return@runCatching true
            val arr = obj.optJSONArray("results") ?: return@runCatching false
            arr.length() > 0 && (0 until arr.length()).none { idx ->
                arr.optJSONObject(idx)?.optJSONObject("location") != null
            }
        }.getOrDefault(false)
    }

    fun parseNominatimSearchResponse(text: String): PlaceSearchResult {
        return runCatching {
            val arr = JSONArray(text)
            val items = mutableListOf<PlaceSearchItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val lat = CoordValidator.parseFiniteDouble(obj.optString("lat")) ?: continue
                val lon = CoordValidator.parseFiniteDouble(obj.optString("lon")) ?: continue
                if (!CoordValidator.isValidLat(lat) || !CoordValidator.isValidLng(lon)) continue
                val name = obj.optString("display_name", "$lat, $lon")
                items.add(PlaceSearchItem(name, "", lat, lon))
            }
            PlaceSearchResult.Success(items)
        }.getOrElse { err ->
            PlaceSearchResult.Error("Nominatim 响应解析失败: ${err.message ?: "未知错误"}")
        }
    }

    private fun tencentError(status: Int, message: String): String = when (status) {
        110, 111, 112, 113, 199 -> "腾讯地图 Key 无效或未开启 WebService 功能（$status）"
        121, 122, 123 -> "腾讯地图 Key 调用配额已用尽（$status）"
        311 -> "腾讯地图 Key 格式错误（311）"
        else -> "腾讯地图搜索失败（$status）: ${message.ifBlank { "未知错误" }}"
    }

    private fun amapError(info: String): String = when {
        info.contains("INVALID_USER_KEY") -> "高德地图 Key 无效，请检查引擎页设置"
        info.contains("OVER_QUOTA") || info.contains("DAILY_QUERY_OVER_LIMIT") ->
            "高德地图 Key 调用配额已用尽"
        info.contains("INVALID_USER_IP") -> "高德地图 Key 当前 IP 未授权"
        info.contains("INVALID_USER_SCODE") -> "高德地图 Key 安全码校验失败"
        else -> "高德地图搜索失败: ${info.ifBlank { "未知错误" }}"
    }

    private fun baiduError(status: Int, message: String): String = when (status) {
        2 -> "百度地图搜索参数错误（2）"
        5, 200, 201, 250, 251, 252 -> "百度地图 Key (AK) 无效或不存在（$status）"
        3, 101, 240, 260, 261 -> "百度地图 Key 未开启地点检索 WebService 权限（$status）"
        102, 210, 211, 220 ->
            "百度地图 Key 校验未通过，请使用服务端 AK 并将 IP 白名单设为 0.0.0.0/0（$status）"
        4, 301, 302, 401, 402 -> "百度地图 Key 调用配额或并发已达上限（$status）"
        else -> "百度地图搜索失败（$status）: ${message.ifBlank { "未知错误" }}"
    }

    suspend fun search(
        query: String,
        source: SearchSource,
        amapKey: String,
        tencentKey: String,
        nearLat: Double,
        nearLng: Double,
        baiduKey: String = ""
    ): PlaceSearchResult = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext PlaceSearchResult.Success(emptyList())
        missingKeyMessage(source, amapKey, tencentKey, baiduKey)?.let {
            return@withContext PlaceSearchResult.Error(it)
        }

        val now = System.currentTimeMillis()
        while (true) {
            val prev = lastRequestMs.get()
            if (prev > 0L && (now - prev) < MIN_REQUEST_INTERVAL_MS) {
                return@withContext PlaceSearchResult.Error("搜索过于频繁，请 1 秒后再试")
            }
            if (lastRequestMs.compareAndSet(prev, now)) break
        }

        val url = when (source) {
            SearchSource.TENCENT -> buildTencentSearchUrl(query, tencentKey, nearLat, nearLng)
            SearchSource.AMAP -> buildAmapSearchUrl(query, amapKey, nearLat, nearLng)
            SearchSource.BAIDU -> buildBaiduSearchUrl(query, baiduKey, nearLat, nearLng)
            SearchSource.NOMINATIM -> buildNominatimUrl(query)
        }
        runCatching {
            val (code, body) = httpGet(url)
            if (code == 429 || code == 403) {
                return@withContext PlaceSearchResult.Error("${source.label} 请求受限或过于频繁，请稍后再试")
            }
            if (code != 200) {
                return@withContext PlaceSearchResult.Error("${source.label} HTTP $code")
            }
            when (source) {
                SearchSource.TENCENT -> parseTencentSearchResponse(body)
                SearchSource.AMAP -> parseAmapSearchResponse(body)
                SearchSource.BAIDU -> {
                    val primary = parseBaiduSearchResponse(body)
                    if (primary is PlaceSearchResult.Success &&
                        primary.items.isEmpty() &&
                        isBaiduCityListOnly(body)
                    ) {
                        val nearbyUrl = buildBaiduNearbySearchUrl(query, baiduKey, nearLat, nearLng)
                        val (nearCode, nearBody) = httpGet(nearbyUrl)
                        if (nearCode == 200) parseBaiduSearchResponse(nearBody) else primary
                    } else {
                        primary
                    }
                }
                SearchSource.NOMINATIM -> parseNominatimSearchResponse(body)
            }
        }.getOrElse { err ->
            PlaceSearchResult.Error(err.message ?: "网络连接失败")
        }
    }

    private fun httpGet(url: String): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            return code to body
        } finally {
            conn.disconnect()
        }
    }
}
