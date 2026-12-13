package io.github.aeroloc.xposed.ui.components

import android.annotation.SuppressLint
import android.graphics.Color as AndroidColor
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewAssetLoader
import com.itos.coui.theme.CouiTheme
import io.github.aeroloc.xposed.model.CoordTransform
import io.github.aeroloc.xposed.model.CoordValidator
import io.github.aeroloc.xposed.model.LatLng
import io.github.aeroloc.xposed.model.RouteWaypoint
import io.github.aeroloc.xposed.model.TileProvider
import io.github.aeroloc.xposed.ui.theme.AtmosphericTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

private const val APP_ASSETS_HOST = "appassets.androidplatform.net"
private const val APP_ASSETS_BASE_URL = "https://$APP_ASSETS_HOST/assets/"

/**
 * Clean opaque Mineral Ceramic (Light) / Obsidian (Dark) canvas.
 * Ensures COUI Scaffold's TopAppBar progressive blur and NavigationBar floating capsule
 * sample a crisp, artifact-free opaque background.
 */
@Composable
fun AtmosphericBackground(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Box(modifier = modifier.background(MaterialTheme.colorScheme.background)) {
        content()
    }
}

/**
 * ColorOS 17 Ceramic / Obsidian Precision Instrument Card.
 * Uses crisp hairline rims and solid elevated surfaces with generous whitespace.
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    elevated: Boolean = false,
    cornerRadius: Dp = 22.dp,
    contentPadding: Dp = 18.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    val isDark = CouiTheme.isDark
    val cs = MaterialTheme.colorScheme
    val containerColor = when {
        isDark && elevated -> cs.surfaceContainerHigh
        isDark -> cs.surfaceContainer
        elevated -> cs.surfaceContainerLow
        else -> cs.surface
    }
    val borderColor = if (isDark) {
        Color.White.copy(alpha = if (elevated) 0.12f else 0.08f)
    } else {
        cs.outlineVariant
    }
    val borderWidth = if (isDark && elevated) 1.dp else 0.75.dp

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(cornerRadius),
        color = containerColor,
        border = BorderStroke(borderWidth, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            content = content
        )
    }
}

/**
 * Semantic status indicator reserved strictly for live operational state.
 */
@Composable
fun StatusPill(
    text: String,
    dotColor: Color,
    modifier: Modifier = Modifier
) {
    val isDark = CouiTheme.isDark
    val bg = dotColor.copy(alpha = if (isDark) 0.16f else 0.10f)
    val border = dotColor.copy(alpha = if (isDark) 0.34f else 0.24f)
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = bg,
        border = BorderStroke(0.75.dp, border)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                color = dotColor,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

data class NominatimResult(
    val displayName: String,
    val lat: Double,
    val lng: Double
)

sealed interface NominatimSearchResult {
    data class Success(val items: List<NominatimResult>) : NominatimSearchResult
    data object RateLimited : NominatimSearchResult
    data class Error(val message: String) : NominatimSearchResult
}

object NominatimPlaceSearcher {
    private const val USER_AGENT = "AeroLoc/1.0 (Android Location Tool)"
    private const val MIN_REQUEST_INTERVAL_MS = 1100L
    private val lastRequestMs = AtomicLong(0L)

    suspend fun search(query: String): NominatimSearchResult = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext NominatimSearchResult.Success(emptyList())

        // Enforce client-side Nominatim usage policy rate limit (<= 1 req/s)
        val now = System.currentTimeMillis()
        while (true) {
            val prev = lastRequestMs.get()
            if (prev > 0L && (now - prev) < MIN_REQUEST_INTERVAL_MS) {
                return@withContext NominatimSearchResult.Error("搜索过于频繁，请 1 秒后再试")
            }
            if (lastRequestMs.compareAndSet(prev, now)) break
        }

        try {
            val encoded = URLEncoder.encode(query.trim(), "UTF-8")
            val url = URL("https://nominatim.openstreetmap.org/search?format=json&limit=6&q=$encoded")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            }
            try {
                val code = conn.responseCode
                if (code == 429 || code == 403) {
                    return@withContext NominatimSearchResult.RateLimited
                }
                if (code != 200) {
                    return@withContext NominatimSearchResult.Error("HTTP $code")
                }
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                val arr = JSONArray(text)
                val results = mutableListOf<NominatimResult>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val lat = CoordValidator.parseFiniteDouble(obj.optString("lat")) ?: continue
                    val lon = CoordValidator.parseFiniteDouble(obj.optString("lon")) ?: continue
                    if (!CoordValidator.isValidLat(lat) || !CoordValidator.isValidLng(lon)) continue
                    val name = obj.optString("display_name", "$lat, $lon")
                    results.add(NominatimResult(name, lat, lon))
                }
                NominatimSearchResult.Success(results)
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            NominatimSearchResult.Error(e.message ?: "网络连接失败")
        }
    }
}

class MapJsBridge(
    private val onTapWgs84: (Double, Double) -> Unit,
    private val onTileStatusChanged: (Boolean) -> Unit = {}
) {
    @JavascriptInterface
    fun onMapTap(lat: Double, lng: Double, isGcj02: Boolean) {
        if (!CoordValidator.isValidLat(lat) || !CoordValidator.isValidLng(lng)) return
        if (isGcj02) {
            val wgs = CoordTransform.gcj02ToWgs84(lat, lng)
            if (!CoordValidator.isValidLat(wgs.lat) || !CoordValidator.isValidLng(wgs.lng)) return
            onTapWgs84(wgs.lat, wgs.lng)
        } else {
            onTapWgs84(lat, lng)
        }
    }

    @JavascriptInterface
    fun onTileStatus(hasError: Boolean) {
        onTileStatusChanged(hasError)
    }
}

private fun formatWaypointsJs(waypoints: List<RouteWaypoint>, usesGcj02: Boolean): String {
    return buildString {
        append("[")
        var written = 0
        waypoints.forEach { wp ->
            if (!CoordValidator.isValidLat(wp.latitude) || !CoordValidator.isValidLng(wp.longitude)) {
                return@forEach
            }
            if (written > 0) append(",")
            val pt = if (usesGcj02) {
                CoordTransform.wgs84ToGcj02(wp.latitude, wp.longitude)
            } else {
                LatLng(wp.latitude, wp.longitude)
            }
            append(String.format(Locale.US, "[%.6f,%.6f]", pt.lat, pt.lng))
            written++
        }
        append("]")
    }
}

/**
 * Interactive Leaflet WebView map picker hardened with WebViewAssetLoader, strict CSP,
 * disabled file/content access, navigation blocking, decoupled marker vs. route JS updates,
 * tile error offline banner, and tile provider attribution.
 */
@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
fun MapPickerWebView(
    latitudeWgs84: Double,
    longitudeWgs84: Double,
    tileProvider: TileProvider,
    isDark: Boolean,
    waypoints: List<RouteWaypoint> = emptyList(),
    routeMode: Boolean = false,
    onMapTapWgs84: (Double, Double) -> Unit,
    onCycleTileProvider: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var loadError by remember { mutableStateOf(false) }
    var tileError by remember { mutableStateOf(false) }

    val effectiveTile = if (tileProvider == TileProvider.CARTO_VOYAGER && isDark) {
        TileProvider.CARTO_DARK
    } else {
        tileProvider
    }

    val safeLat = CoordValidator.sanitizeLat(latitudeWgs84)
    val safeLng = CoordValidator.sanitizeLng(longitudeWgs84)

    val mapPoint = remember(safeLat, safeLng, effectiveTile) {
        if (effectiveTile.usesGcj02) {
            CoordTransform.wgs84ToGcj02(safeLat, safeLng)
        } else {
            LatLng(safeLat, safeLng)
        }
    }

    val latestOnMapTap by rememberUpdatedState(onMapTapWgs84)
    val latestMapPoint by rememberUpdatedState(mapPoint)
    val latestWaypoints by rememberUpdatedState(waypoints)
    val latestEffectiveTile by rememberUpdatedState(effectiveTile)

    val htmlContent = remember(effectiveTile, isDark) {
        buildLeafletHtml(effectiveTile, isDark)
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.let { wv ->
                runCatching {
                    wv.removeJavascriptInterface("AeroLocBridge")
                    wv.stopLoading()
                    wv.destroy()
                }
            }
            webViewRef = null
        }
    }

    // Decoupled live marker update (500ms ticks do NOT tear down or redraw route layers)
    LaunchedEffect(mapPoint, webViewRef) {
        val wv = webViewRef ?: return@LaunchedEffect
        val js = String.format(
            Locale.US,
            "if(window.updateMarker){window.updateMarker(%.6f, %.6f);}else{window.__pendingMarker=[%.6f,%.6f];}",
            mapPoint.lat,
            mapPoint.lng,
            mapPoint.lat,
            mapPoint.lng
        )
        wv.evaluateJavascript(js, null)
    }

    // Decoupled route update (runs ONLY when waypoints list or tile coordinate system changes)
    LaunchedEffect(waypoints, effectiveTile, webViewRef) {
        val wv = webViewRef ?: return@LaunchedEffect
        val wpJson = formatWaypointsJs(waypoints, effectiveTile.usesGcj02)
        wv.evaluateJavascript(
            "if(window.updateRoute){window.updateRoute($wpJson);}else{window.__pendingRoute=$wpJson;}",
            null
        )
    }

    val mapShape = RoundedCornerShape(18.dp)
    val mapBorderColor = if (isDark) {
        Color.White.copy(alpha = 0.10f)
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    val overlayScrim = if (isDark) Color(0xE60A0C0B) else Color(0xEBFFFFFF)
    val overlayTextColor = if (isDark) AtmosphericTokens.DarkOnSurface else AtmosphericTokens.LightOnSurface
    val warnColor = AtmosphericTokens.statusWarning(isDark)

    Box(
        modifier = modifier
            .clip(mapShape)
            .border(0.75.dp, mapBorderColor, mapShape)
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val assetLoader = WebViewAssetLoader.Builder()
                    .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(ctx))
                    .build()

                WebView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    setBackgroundColor(
                        if (isDark) AndroidColor.parseColor("#161618")
                        else AndroidColor.parseColor("#F8F9FB")
                    )
                    tag = "${effectiveTile.id}_$isDark" 
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.cacheMode = WebSettings.LOAD_DEFAULT
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW

                    setOnTouchListener { v, event ->
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                                v.parent?.requestDisallowInterceptTouchEvent(true)
                            }
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                v.parent?.requestDisallowInterceptTouchEvent(false)
                            }
                        }
                        false
                    }

                    addJavascriptInterface(
                        MapJsBridge(
                            onTapWgs84 = { lat, lng ->
                                post { latestOnMapTap(lat, lng) }
                            },
                            onTileStatusChanged = { hasError ->
                                post { tileError = hasError }
                            }
                        ),
                        "AeroLocBridge"
                    )
                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest
                        ): WebResourceResponse? {
                            return assetLoader.shouldInterceptRequest(request.url)
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            // Block all navigation outside appassets.androidplatform.net
                            return request?.url?.host != APP_ASSETS_HOST
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            val curPt = latestMapPoint
                            val wpJson = formatWaypointsJs(latestWaypoints, latestEffectiveTile.usesGcj02)
                            val markerJs = String.format(
                                Locale.US,
                                "if(window.updateMarker){window.updateMarker(%.6f, %.6f);}",
                                curPt.lat,
                                curPt.lng
                            )
                            view?.evaluateJavascript(markerJs, null)
                            view?.evaluateJavascript("if(window.updateRoute){window.updateRoute($wpJson);}", null)
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?
                        ) {
                            if (request?.isForMainFrame == true) {
                                loadError = true
                            }
                        }
                    }
                    loadDataWithBaseURL(APP_ASSETS_BASE_URL, htmlContent, "text/html", "UTF-8", null)
                    webViewRef = this
                }
            },
            update = { wv ->
                val expectedTag = "${effectiveTile.id}_$isDark"
                if (wv.tag != expectedTag) {
                    wv.tag = expectedTag
                    loadError = false
                    tileError = false
                    wv.loadDataWithBaseURL(APP_ASSETS_BASE_URL, htmlContent, "text/html", "UTF-8", null)
                }
            }
        )

        if (loadError) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(overlayScrim)
                    .padding(16.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "地图瓦片离线不可用，可直接通过下方经纬度输入框精确设定坐标。",
                    color = overlayTextColor,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        // Compact offline / tile-unavailable hint pill (auto-hides once tiles load)
        if (tileError && !loadError) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .then(
                        if (onCycleTileProvider != null) {
                            Modifier.clickable { onCycleTileProvider() }
                        } else {
                            Modifier
                        }
                    ),
                shape = CircleShape,
                color = overlayScrim,
                border = BorderStroke(0.75.dp, warnColor.copy(alpha = 0.55f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(warnColor)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (onCycleTileProvider != null) {
                            "瓦片加载受限 · 点此切换图源"
                        } else {
                            "瓦片加载受限 · 可切换图源或手动输入"
                        },
                        color = overlayTextColor,
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }

        // Floating corner hint indicating map mode & tile source
        Surface(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(10.dp),
            shape = CircleShape,
            color = overlayScrim,
            border = BorderStroke(0.75.dp, mapBorderColor)
        ) {
            Text(
                text = if (routeMode) "点击地图添加航点 · ${effectiveTile.label}" else "点击地图选点 · ${effectiveTile.label}",
                color = overlayTextColor,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
            )
        }
    }
}

private fun buildLeafletHtml(tileProvider: TileProvider, isDark: Boolean): String {
    val tileUrl = when (tileProvider) {
        TileProvider.CARTO_VOYAGER -> "https://{s}.basemaps.cartocdn.com/rastertiles/voyager/{z}/{x}/{y}{r}.png"
        TileProvider.CARTO_DARK -> "https://{s}.basemaps.cartocdn.com/dark_all/{z}/{x}/{y}{r}.png"
        TileProvider.OSM_STANDARD -> "https://tile.openstreetmap.org/{z}/{x}/{y}.png"
        TileProvider.AMAP_STANDARD -> "https://webrd0{s}.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8&x={x}&y={y}&z={z}"
    }
    val subdomains = when (tileProvider) {
        TileProvider.AMAP_STANDARD -> "['1','2','3','4']"
        TileProvider.OSM_STANDARD -> "[]"
        else -> "['a','b','c','d']"
    }
    val attribution = when (tileProvider) {
        TileProvider.CARTO_VOYAGER, TileProvider.CARTO_DARK -> "© OpenStreetMap contributors · © CARTO"
        TileProvider.OSM_STANDARD -> "© OpenStreetMap contributors"
        TileProvider.AMAP_STANDARD -> "© AutoNavi / 高德地图"
    }
    val isGcj = tileProvider.usesGcj02
    val isDarkTile = tileProvider == TileProvider.CARTO_DARK
    val bgHex = if (isDarkTile) "#161618" else "#F8F9FB"
    val offlineTextHex = if (isDarkTile) "#949BA3" else "#666C73"
    val accentHex = if (isDark) "#2B8EFF" else "#007AFF"
    val waypointHex = if (isDark) "#FBBF24" else "#D97706"
    val gridLineColor = if (isDarkTile) "rgba(255,255,255,0.08)" else "rgba(0,122,255,0.10)"
    val gridLabelColor = if (isDarkTile) "rgba(255,255,255,0.34)" else "rgba(0,122,255,0.42)"

    return """
<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no"/>
<meta http-equiv="Content-Security-Policy" content="default-src 'self' https://appassets.androidplatform.net; img-src 'self' data: blob: https://*.is.autonavi.com https://*.openstreetmap.org https://tile.openstreetmap.org https://*.basemaps.cartocdn.com; style-src 'self' 'unsafe-inline' https://appassets.androidplatform.net; script-src 'self' 'unsafe-inline' https://appassets.androidplatform.net;">
<link rel="stylesheet" href="https://appassets.androidplatform.net/assets/leaflet/leaflet.min.css"/>
<script src="https://appassets.androidplatform.net/assets/leaflet/leaflet.min.js"></script>
<style>
  :root { color-scheme: light dark; }
  html, body, #map { height: 100%; width: 100%; margin: 0; padding: 0; background: $bgHex; touch-action: none; }
  @media (prefers-reduced-motion: reduce) {
    .leaflet-fade-anim .leaflet-tile, .leaflet-zoom-anim .leaflet-zoom-animated { transition: none !important; }
  }
  .offline-msg { color: $offlineTextHex; font-family: sans-serif; font-size: 13px; text-align: center; padding-top: 40%; }
  .leaflet-control-attribution {
    background: rgba(17, 19, 21, 0.65) !important;
    color: rgba(242, 244, 247, 0.88) !important;
    font-size: 10px !important;
    padding: 2px 6px !important;
    border-top-left-radius: 6px;
  }
</style>
</head>
<body>
<div id="map"></div>
<script>
  if (typeof L === 'undefined') {
    document.getElementById('map').innerHTML = '<div class="offline-msg">当前处于离线模式，Leaflet 地图未能加载。<br/>请使用下方手动经纬度输入。</div>';
  } else {
    var map = L.map('map', { zoomControl: false, attributionControl: true }).setView([39.9042, 116.4074], 13);
    if (map.attributionControl) {
      map.attributionControl.setPrefix(false);
    }

    // Built-in coordinate grid fallback layer so the map is never blank even offline
    var CoordGridLayer = L.GridLayer.extend({
      createTile: function(coords) {
        var tile = document.createElement('canvas');
        var size = this.getTileSize();
        tile.width = size.x;
        tile.height = size.y;
        var ctx = tile.getContext('2d');
        if (ctx) {
          ctx.strokeStyle = '$gridLineColor';
          ctx.lineWidth = 1;
          ctx.strokeRect(0.5, 0.5, size.x - 1, size.y - 1);
          ctx.beginPath();
          var step = size.x / 4;
          for (var i = 1; i < 4; i++) {
            var pos = Math.floor(i * step) + 0.5;
            ctx.moveTo(pos, 0); ctx.lineTo(pos, size.y);
            ctx.moveTo(0, pos); ctx.lineTo(size.x, pos);
          }
          ctx.stroke();
          ctx.fillStyle = '$gridLabelColor';
          ctx.font = '10px sans-serif';
          ctx.fillText('Z' + coords.z + ' (' + coords.x + ',' + coords.y + ')', 8, 18);
        }
        return tile;
      }
    });
    new CoordGridLayer({ zIndex: 1 }).addTo(map);

    var tileLayer = L.tileLayer('$tileUrl', {
      subdomains: $subdomains,
      maxZoom: 19,
      zIndex: 2,
      attribution: '$attribution'
    }).addTo(map);

    var tileErrorCount = 0;
    var tileStatusTimer = null;
    var lastReportedError = false;
    function scheduleTileStatus(isError) {
      if (tileStatusTimer) clearTimeout(tileStatusTimer);
      tileStatusTimer = setTimeout(function() {
        if (lastReportedError !== isError) {
          lastReportedError = isError;
          if (window.AeroLocBridge && window.AeroLocBridge.onTileStatus) {
            window.AeroLocBridge.onTileStatus(isError);
          }
        }
      }, 350);
    }
    tileLayer.on('tileerror', function() {
      tileErrorCount++;
      if (tileErrorCount >= 2) {
        scheduleTileStatus(true);
      }
    });
    tileLayer.on('tileload', function() {
      tileErrorCount = 0;
      scheduleTileStatus(false);
    });

    var marker = L.circleMarker([39.9042, 116.4074], {
      radius: 8, color: '#ffffff', weight: 2.5, fillColor: '$accentHex', fillOpacity: 0.96
    }).addTo(map);
    var polyline = L.polyline([], { color: '$accentHex', weight: 3.5, opacity: 0.92 }).addTo(map);
    var wpLayer = L.layerGroup().addTo(map);
    var hasCentered = false;

    map.on('click', function(e) {
      marker.setLatLng(e.latlng);
      if (window.AeroLocBridge) {
        window.AeroLocBridge.onMapTap(e.latlng.lat, e.latlng.lng, $isGcj);
      }
    });

    window.updateMarker = function(lat, lng) {
      if (!isFinite(lat) || !isFinite(lng)) return;
      marker.setLatLng([lat, lng]);
      if (!hasCentered || map.distance(map.getCenter(), [lat, lng]) > 1500) {
        map.setView([lat, lng], map.getZoom());
        hasCentered = true;
      }
    };

    window.updateRoute = function(waypoints) {
      wpLayer.clearLayers();
      if (waypoints && waypoints.length > 0) {
        polyline.setLatLngs(waypoints);
        for (var i = 0; i < waypoints.length; i++) {
          L.circleMarker(waypoints[i], {
            radius: 5, color: '#ffffff', weight: 1.5, fillColor: '$waypointHex', fillOpacity: 0.92
          }).addTo(wpLayer);
        }
      } else {
        polyline.setLatLngs([]);
      }
    };

    if (window.__pendingMarker) {
      window.updateMarker(window.__pendingMarker[0], window.__pendingMarker[1]);
      window.__pendingMarker = null;
    }
    if (window.__pendingRoute) {
      window.updateRoute(window.__pendingRoute);
      window.__pendingRoute = null;
    }

    var mapEl = document.getElementById('map');
    if (typeof ResizeObserver !== 'undefined' && mapEl) {
      new ResizeObserver(function() {
        map.invalidateSize(true);
      }).observe(mapEl);
    }
    window.addEventListener('resize', function() {
      map.invalidateSize(true);
    });
    setTimeout(function() { map.invalidateSize(true); }, 120);
  }
</script>
</body>
</html>
    """.trimIndent()
}
