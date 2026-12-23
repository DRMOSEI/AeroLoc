package io.github.aeroloc.xposed.ui.components

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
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
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.theme.CouiTheme
import io.github.aeroloc.xposed.model.CoordTransform
import io.github.aeroloc.xposed.model.CoordValidator
import io.github.aeroloc.xposed.model.MapProjection
import io.github.aeroloc.xposed.model.RouteWaypoint
import io.github.aeroloc.xposed.model.TileProvider
import io.github.aeroloc.xposed.ui.theme.AtmosphericTokens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow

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

/**
 * Shared in-memory LRU tile cache + bounded IO fetcher used across LocationScreen and RouteScreen.
 * Eliminates WebView startup delay and Android 17 / COUI offscreen GraphicsLayer clipping bugs.
 */
private object MapTileStore {
    private const val USER_AGENT = "AeroLoc/1.0 (Android Location Tool)"
    private const val MAX_CACHED_TILES = 128
    private const val RETRY_COOLDOWN_MS = 8_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val fetchPermits = Semaphore(6)
    private val cache = object : LruCache<String, ImageBitmap>(MAX_CACHED_TILES) {}
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val failedAtMs = ConcurrentHashMap<String, Long>()
    private val consecutiveErrors = ConcurrentHashMap<TileProvider, AtomicInteger>()

    val revision = mutableIntStateOf(0)
    val providerHasError = mutableStateOf<Map<TileProvider, Boolean>>(emptyMap())

    private fun tileKey(provider: TileProvider, z: Int, tx: Int, ty: Int): String {
        val normX = if (provider.usesBd09) tx else Math.floorMod(tx, 1 shl z)
        return "${provider.id}/$z/$normX/$ty"
    }

    fun getCached(provider: TileProvider, z: Int, tx: Int, ty: Int): ImageBitmap? {
        return synchronized(cache) {
            cache.get(tileKey(provider, z, tx, ty))
        }
    }

    fun requestTile(provider: TileProvider, z: Int, tx: Int, ty: Int) {
        val url = MapProjection.buildTileUrl(provider, z, tx, ty) ?: return
        val key = tileKey(provider, z, tx, ty)
        if (getCached(provider, z, tx, ty) != null) return
        val lastFail = failedAtMs[key]
        if (lastFail != null && System.currentTimeMillis() - lastFail < RETRY_COOLDOWN_MS) return
        if (!inFlight.add(key)) return

        scope.launch {
            try {
                val bmp = fetchPermits.withPermit { downloadTile(url) }
                if (bmp != null) {
                    synchronized(cache) { cache.put(key, bmp) }
                    failedAtMs.remove(key)
                    consecutiveErrors.computeIfAbsent(provider) { AtomicInteger(0) }.set(0)
                    updateErrorFlag(provider, false)
                    launch(Dispatchers.Main.immediate) {
                        revision.intValue = revision.intValue + 1
                    }
                } else {
                    failedAtMs[key] = System.currentTimeMillis()
                    val count = consecutiveErrors.computeIfAbsent(provider) { AtomicInteger(0) }.incrementAndGet()
                    if (count >= 3) {
                        updateErrorFlag(provider, true)
                    }
                }
            } finally {
                inFlight.remove(key)
            }
        }
    }

    private fun updateErrorFlag(provider: TileProvider, hasError: Boolean) {
        if (providerHasError.value[provider] == hasError) return
        scope.launch(Dispatchers.Main.immediate) {
            val current = providerHasError.value
            if (current[provider] != hasError) {
                providerHasError.value = current + (provider to hasError)
            }
        }
    }

    private fun downloadTile(urlString: String): ImageBitmap? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 6000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "image/png,image/webp,image/*;q=0.9,*/*;q=0.8")
            }
            if (conn.responseCode !in 200..299) return null
            val bytes = conn.inputStream.use { it.readBytes() }
            if (bytes.isEmpty()) return null
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}

class MapZoomController {
    private var onZoomDelta: ((Double) -> Unit)? = null
    private var onCenterTo: ((Double, Double) -> Unit)? = null

    internal fun attach(
        zoomHandler: ((Double) -> Unit)?,
        centerHandler: ((Double, Double) -> Unit)? = null
    ) {
        onZoomDelta = zoomHandler
        onCenterTo = centerHandler
    }

    fun zoomIn() {
        onZoomDelta?.invoke(1.0)
    }

    fun zoomOut() {
        onZoomDelta?.invoke(-1.0)
    }

    fun centerOn(latitudeWgs84: Double, longitudeWgs84: Double) {
        if (CoordValidator.isValidLat(latitudeWgs84) && CoordValidator.isValidLng(longitudeWgs84)) {
            onCenterTo?.invoke(latitudeWgs84, longitudeWgs84)
        }
    }
}

/**
 * 120fps native Jetpack Compose GPU Canvas interactive tile map picker.
 * Supports AMap (GCJ-02), Tencent (GCJ-02 TMS), Baidu (BD-09 Clarke-1866 Mercator), and OSM (WGS-84),
 * with drag panning, pinch-to-zoom, single-tap coordinate picking, offline grid fallback,
 * shared cross-tab tile caching, and full compatibility with COUI frosted glass backdrops.
 */
@Composable
fun MapPickerWebView(
    latitudeWgs84: Double,
    longitudeWgs84: Double,
    tileProvider: TileProvider,
    isDark: Boolean,
    waypoints: List<RouteWaypoint> = emptyList(),
    routeMode: Boolean = false,
    previewLatitudeWgs84: Double? = null,
    previewLongitudeWgs84: Double? = null,
    previewIsRealLocation: Boolean = false,
    onMapTapWgs84: (Double, Double) -> Unit,
    onCycleTileProvider: (() -> Unit)? = null,
    zoomController: MapZoomController? = null,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current.density
    val safeLat = CoordValidator.sanitizeLat(latitudeWgs84)
    val safeLng = CoordValidator.sanitizeLng(longitudeWgs84)

    var centerLat by remember { mutableDoubleStateOf(safeLat) }
    var centerLng by remember { mutableDoubleStateOf(safeLng) }
    var zoom by remember { mutableDoubleStateOf(13.0) }
    var hasInitializedCenter by remember { mutableStateOf(false) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    val latestTileProvider by rememberUpdatedState(tileProvider)
    val latestOnMapTap by rememberUpdatedState(onMapTapWgs84)
    val latestCanvasSize by rememberUpdatedState(canvasSize)

    val hasPreview = previewLatitudeWgs84 != null &&
        previewLongitudeWgs84 != null &&
        CoordValidator.isValidLat(previewLatitudeWgs84) &&
        CoordValidator.isValidLng(previewLongitudeWgs84)

    // Keep zoom within provider bounds when switching tile providers
    LaunchedEffect(tileProvider) {
        val minZ = MapProjection.minZoom(tileProvider).toDouble()
        val maxZ = MapProjection.maxZoom(tileProvider).toDouble()
        zoom = zoom.coerceIn(minZ, maxZ)
    }

    // Auto-center on initial load or large coordinate jumps (> 1500m), unless previewing a search result
    LaunchedEffect(safeLat, safeLng) {
        if (!hasInitializedCenter || (!hasPreview && CoordTransform.haversineMeters(centerLat, centerLng, safeLat, safeLng) > 1500.0)) {
            centerLat = safeLat
            centerLng = safeLng
            hasInitializedCenter = true
        }
    }

    DisposableEffect(zoomController) {
        zoomController?.attach(
            zoomHandler = { delta ->
                val provider = latestTileProvider
                val minZ = MapProjection.minZoom(provider).toDouble()
                val maxZ = MapProjection.maxZoom(provider).toDouble()
                zoom = (floor(zoom + 0.5) + delta).coerceIn(minZ, maxZ)
            },
            centerHandler = { lat, lng ->
                centerLat = CoordValidator.sanitizeLat(lat)
                centerLng = CoordValidator.sanitizeLng(lng)
                hasInitializedCenter = true
            }
        )
        onDispose {
            zoomController?.attach(null, null)
        }
    }

    val tileRevision = MapTileStore.revision.intValue
    val tileError = MapTileStore.providerHasError.value[tileProvider] == true

    val mapShape = RoundedCornerShape(18.dp)
    val mapBorderColor = if (isDark) {
        Color.White.copy(alpha = 0.10f)
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    val mapBgColor = if (isDark) Color(0xFF161618) else Color(0xFFF8F9FB)
    val gridLineColor = if (isDark) Color.White.copy(alpha = 0.08f) else Color(0xFF007AFF).copy(alpha = 0.10f)
    val accentColor = if (isDark) Color(0xFF2B8EFF) else Color(0xFF007AFF)
    val waypointColor = if (isDark) Color(0xFFFBBF24) else Color(0xFFD97706)
    val overlayScrim = if (isDark) Color(0xE60A0C0B) else Color(0xEBFFFFFF)
    val overlayTextColor = if (isDark) AtmosphericTokens.DarkOnSurface else AtmosphericTokens.LightOnSurface
    val warnColor = AtmosphericTokens.statusWarning(isDark)

    Box(
        modifier = modifier
            .clip(mapShape)
            .background(mapBgColor)
            .border(0.75.dp, mapBorderColor, mapShape)
            .onSizeChanged { canvasSize = it }
            .pointerInput(density) {
                val tapSlop = viewConfiguration.touchSlop * 0.65f
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val downPos = down.position
                    var hasDragged = false
                    var wasMultiTouch = false

                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break

                        val provider = latestTileProvider
                        val size = latestCanvasSize
                        val halfW = size.width / 2.0
                        val halfH = size.height / 2.0

                        if (pressed.size >= 2) {
                            wasMultiTouch = true
                            hasDragged = true
                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            val centroid = event.calculateCentroid(useCurrent = true)
                            if (size.width > 0 && size.height > 0 && zoomChange.isFinite() && zoomChange > 0f) {
                                val oldZ = zoom
                                val minZ = MapProjection.minZoom(provider).toDouble()
                                val maxZ = MapProjection.maxZoom(provider).toDouble()
                                val newZ = (oldZ + ln(zoomChange.toDouble()) / ln(2.0)).coerceIn(minZ, maxZ)

                                val oldCenterWorld = MapProjection.wgs84ToWorldCss(centerLat, centerLng, oldZ, provider)
                                val anchorCssX = oldCenterWorld.x + (centroid.x - halfW) / density
                                val anchorCssY = oldCenterWorld.y + (centroid.y - halfH) / density
                                val scaleRatio = 2.0.pow(newZ - oldZ)
                                val newAnchorX = anchorCssX * scaleRatio
                                val newAnchorY = anchorCssY * scaleRatio
                                val newCenterCssX = newAnchorX - (centroid.x - halfW + panChange.x) / density
                                val newCenterCssY = newAnchorY - (centroid.y - halfH + panChange.y) / density
                                val newCenter = MapProjection.worldCssToWgs84(newCenterCssX, newCenterCssY, newZ, provider)
                                if (CoordValidator.isValidLat(newCenter.lat) && CoordValidator.isValidLng(newCenter.lng)) {
                                    zoom = newZ
                                    centerLat = newCenter.lat
                                    centerLng = newCenter.lng
                                }
                            }
                            event.changes.forEach { it.consume() }
                        } else if (!wasMultiTouch) {
                            val change = pressed[0]
                            val delta = change.positionChange()
                            val dragVec = if (!hasDragged) {
                                if ((change.position - downPos).getDistance() > tapSlop) {
                                    hasDragged = true
                                    change.position - downPos
                                } else {
                                    Offset.Zero
                                }
                            } else {
                                delta
                            }
                            if (hasDragged) {
                                if (dragVec != Offset.Zero) {
                                    val oldCenterWorld = MapProjection.wgs84ToWorldCss(centerLat, centerLng, zoom, provider)
                                    val newCenterCssX = oldCenterWorld.x - dragVec.x / density
                                    val newCenterCssY = oldCenterWorld.y - dragVec.y / density
                                    val newCenter = MapProjection.worldCssToWgs84(newCenterCssX, newCenterCssY, zoom, provider)
                                    if (CoordValidator.isValidLat(newCenter.lat) && CoordValidator.isValidLng(newCenter.lng)) {
                                        centerLat = newCenter.lat
                                        centerLng = newCenter.lng
                                    }
                                }
                                change.consume()
                            }
                        }
                    }

                    if (!hasDragged && !wasMultiTouch) {
                        val size = latestCanvasSize
                        if (size.width > 0 && size.height > 0) {
                            val provider = latestTileProvider
                            val centerWorld = MapProjection.wgs84ToWorldCss(centerLat, centerLng, zoom, provider)
                            val tapCssX = centerWorld.x + (downPos.x - size.width / 2.0) / density
                            val tapCssY = centerWorld.y + (downPos.y - size.height / 2.0) / density
                            val tappedWgs = MapProjection.worldCssToWgs84(tapCssX, tapCssY, zoom, provider)
                            if (CoordValidator.isValidLat(tappedWgs.lat) && CoordValidator.isValidLng(tappedWgs.lng)) {
                                latestOnMapTap(tappedWgs.lat, tappedWgs.lng)
                            }
                        }
                    }
                }
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            // Observe tileRevision so newly fetched tiles trigger immediate GPU redraw
            @Suppress("UNUSED_EXPRESSION")
            tileRevision

            val widthPx = size.width
            val heightPx = size.height
            if (widthPx <= 0f || heightPx <= 0f) return@Canvas

            val halfW = widthPx / 2.0
            val halfH = heightPx / 2.0
            val minZ = MapProjection.minZoom(tileProvider)
            val maxZ = MapProjection.maxZoom(tileProvider)
            val clampedZoom = zoom.coerceIn(minZ.toDouble(), maxZ.toDouble())
            val tileZ = floor(clampedZoom).toInt().coerceIn(minZ, maxZ)
            val zoomScale = 2.0.pow(clampedZoom - tileZ)
            val tileDrawPx = MapProjection.TILE_SIZE * density * zoomScale

            val centerWorldAtTileZ = MapProjection.wgs84ToWorldCss(centerLat, centerLng, tileZ.toDouble(), tileProvider)
            val halfCssW = (halfW / density) / zoomScale
            val halfCssH = (halfH / density) / zoomScale

            val minTx = floor((centerWorldAtTileZ.x - halfCssW) / MapProjection.TILE_SIZE).toInt()
            val maxTx = floor((centerWorldAtTileZ.x + halfCssW) / MapProjection.TILE_SIZE).toInt()
            val minTy = floor((centerWorldAtTileZ.y - halfCssH) / MapProjection.TILE_SIZE).toInt()
            val maxTy = floor((centerWorldAtTileZ.y + halfCssH) / MapProjection.TILE_SIZE).toInt()

            // 1. Offline coordinate grid + raster tiles
            val gridStrokePx = 1f
            for (ty in minTy..maxTy) {
                for (tx in minTx..maxTx) {
                    val leftF = (halfW + (tx * MapProjection.TILE_SIZE - centerWorldAtTileZ.x) * density * zoomScale).toFloat()
                    val topF = (halfH + (ty * MapProjection.TILE_SIZE - centerWorldAtTileZ.y) * density * zoomScale).toFloat()
                    val leftI = floor(leftF).toInt()
                    val topI = floor(topF).toInt()
                    val rightI = ceil(leftF + tileDrawPx.toFloat()).toInt()
                    val bottomI = ceil(topF + tileDrawPx.toFloat()).toInt()
                    val dstSize = IntSize((rightI - leftI).coerceAtLeast(1), (bottomI - topI).coerceAtLeast(1))

                    val tileBitmap = MapTileStore.getCached(tileProvider, tileZ, tx, ty)
                    if (tileBitmap != null) {
                        drawImage(
                            image = tileBitmap,
                            dstOffset = IntOffset(leftI, topI),
                            dstSize = dstSize,
                            filterQuality = FilterQuality.Low
                        )
                    } else {
                        // Draw subtle offline grid cell first
                        val step = tileDrawPx.toFloat() / 4f
                        for (g in 0..3) {
                            val gx = leftF + g * step
                            val gy = topF + g * step
                            drawLine(gridLineColor, Offset(gx, topF), Offset(gx, topF + tileDrawPx.toFloat()), gridStrokePx)
                            drawLine(gridLineColor, Offset(leftF, gy), Offset(leftF + tileDrawPx.toFloat(), gy), gridStrokePx)
                        }

                        // Instant parent-tile placeholder while higher-resolution tile loads
                        if (tileZ > minZ) {
                            val parentZ = tileZ - 1
                            val ptx = Math.floorDiv(tx, 2)
                            val pty = Math.floorDiv(ty, 2)
                            val parentBmp = MapTileStore.getCached(tileProvider, parentZ, ptx, pty)
                            if (parentBmp != null) {
                                val subX = Math.floorMod(tx, 2)
                                val subY = Math.floorMod(ty, 2)
                                val halfBmpW = (parentBmp.width / 2).coerceAtLeast(1)
                                val halfBmpH = (parentBmp.height / 2).coerceAtLeast(1)
                                drawImage(
                                    image = parentBmp,
                                    srcOffset = IntOffset(subX * halfBmpW, subY * halfBmpH),
                                    srcSize = IntSize(halfBmpW, halfBmpH),
                                    dstOffset = IntOffset(leftI, topI),
                                    dstSize = dstSize,
                                    filterQuality = FilterQuality.Low
                                )
                            }
                        }

                        MapTileStore.requestTile(tileProvider, tileZ, tx, ty)
                    }
                }
            }

            // Helper to project any WGS-84 point to current canvas screen coordinates
            val centerWorldNow = MapProjection.wgs84ToWorldCss(centerLat, centerLng, clampedZoom, tileProvider)
            fun wgs84ToScreen(lat: Double, lng: Double): Offset {
                val wp = MapProjection.wgs84ToWorldCss(lat, lng, clampedZoom, tileProvider)
                val sx = (halfW + (wp.x - centerWorldNow.x) * density).toFloat()
                val sy = (halfH + (wp.y - centerWorldNow.y) * density).toFloat()
                return Offset(sx, sy)
            }

            // 2. Route polyline + waypoint dots
            if (waypoints.isNotEmpty()) {
                val points = waypoints.mapNotNull { wp ->
                    if (CoordValidator.isValidLat(wp.latitude) && CoordValidator.isValidLng(wp.longitude)) {
                        wgs84ToScreen(wp.latitude, wp.longitude)
                    } else null
                }
                if (points.size >= 2) {
                    val path = Path().apply {
                        moveTo(points[0].x, points[0].y)
                        for (i in 1 until points.size) {
                            lineTo(points[i].x, points[i].y)
                        }
                    }
                    drawPath(
                        path = path,
                        color = Color.White.copy(alpha = 0.85f),
                        style = Stroke(width = 5.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                    drawPath(
                        path = path,
                        color = accentColor.copy(alpha = 0.94f),
                        style = Stroke(width = 3.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                }
                points.forEach { pt ->
                    drawCircle(color = Color.White, radius = 6.5.dp.toPx(), center = pt)
                    drawCircle(color = waypointColor, radius = 4.8.dp.toPx(), center = pt)
                }
            }

            // 3. Current location marker
            val markerOffset = wgs84ToScreen(safeLat, safeLng)
            drawCircle(color = accentColor.copy(alpha = 0.22f), radius = 14.dp.toPx(), center = markerOffset)
            drawCircle(color = Color.White, radius = 9.dp.toPx(), center = markerOffset)
            drawCircle(color = accentColor, radius = 6.5.dp.toPx(), center = markerOffset)

            // 4. Optional pending preview marker (real location / search / map tap, shown before user clicks "应用坐标")
            if (previewLatitudeWgs84 != null &&
                previewLongitudeWgs84 != null &&
                CoordValidator.isValidLat(previewLatitudeWgs84) &&
                CoordValidator.isValidLng(previewLongitudeWgs84)
            ) {
                val previewPinColor = if (previewIsRealLocation) {
                    AtmosphericTokens.statusSuccess(isDark)
                } else {
                    waypointColor
                }
                val previewOffset = wgs84ToScreen(previewLatitudeWgs84, previewLongitudeWgs84)
                drawCircle(color = previewPinColor.copy(alpha = 0.26f), radius = 16.dp.toPx(), center = previewOffset)
                drawCircle(color = Color.White, radius = 9.5.dp.toPx(), center = previewOffset)
                drawCircle(color = previewPinColor, radius = 6.8.dp.toPx(), center = previewOffset)
            }
        }

        // Compact offline / tile-unavailable hint pill (auto-hides once tiles load)
        if (tileError) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 12.dp, vertical = 26.dp)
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

        val hasPreviewPin = previewLatitudeWgs84 != null &&
            previewLongitudeWgs84 != null &&
            CoordValidator.isValidLat(previewLatitudeWgs84) &&
            CoordValidator.isValidLng(previewLongitudeWgs84)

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
                text = when {
                    routeMode -> "点击地图添加航点 · ${tileProvider.label}"
                    hasPreviewPin && previewIsRealLocation -> "预览真实位置 · ${tileProvider.label}"
                    hasPreviewPin -> "待应用预览 · ${tileProvider.label}"
                    else -> "点击地图选点 · ${tileProvider.label}"
                },
                color = overlayTextColor,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
            )
        }

        // Bottom-right tile provider attribution badge
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .clip(RoundedCornerShape(topStart = 6.dp))
                .background(Color(0xA6111315))
                .padding(horizontal = 6.dp, vertical = 2.dp)
        ) {
            Text(
                text = MapProjection.attributionFor(tileProvider),
                color = Color(0xE0F2F4F7),
                fontSize = 10.sp,
                lineHeight = 12.sp
            )
        }
    }
}
