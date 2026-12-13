package io.github.aeroloc.xposed.engine

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import io.github.aeroloc.xposed.MainActivity
import io.github.aeroloc.xposed.R
import io.github.aeroloc.xposed.data.AeroLocRepository
import io.github.aeroloc.xposed.model.CoordTransform
import io.github.aeroloc.xposed.model.SpeedPreset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min

class JoystickOverlayService : Service() {

    companion object {
        private const val CHANNEL_ID = "aeroloc_joystick_channel"
        private const val NOTIFICATION_ID = 10201
        private const val ACTION_STOP = "io.github.tomorisuki2333.fakelocation.action.STOP_JOYSTICK"
        private const val DEADZONE = 0.08f

        @Volatile
        private var activeInstance: JoystickOverlayService? = null

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _serviceError = MutableStateFlow<String?>(null)
        val serviceError: StateFlow<String?> = _serviceError.asStateFlow()

        fun clearError() {
            _serviceError.value = null
        }

        /**
         * Reconciles UI-observed running state with the live service instance safely.
         */
        fun reconcileRunningState() {
            _isRunning.value = activeInstance != null
        }

        fun start(context: Context): Result<Unit> {
            if (!Settings.canDrawOverlays(context)) {
                val err = SecurityException("未授予悬浮窗权限")
                _serviceError.value = err.message
                return Result.failure(err)
            }
            return runCatching {
                _serviceError.value = null
                val intent = Intent(context, JoystickOverlayService::class.java)
                context.startForegroundService(intent)
                Unit
            }.onFailure { err ->
                _serviceError.value = "悬浮摇杆服务启动失败: ${err.message ?: err.javaClass.simpleName}"
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, JoystickOverlayService::class.java))
        }
    }

    private lateinit var windowManager: WindowManager
    private var rootView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var moveLoopJob: Job? = null

    @Volatile
    private var stickX: Float = 0f
    @Volatile
    private var stickY: Float = 0f
    @Volatile
    private var stickMagnitude: Float = 0f
    @Volatile
    private var stickBearingDeg: Float = 0f
    @Volatile
    private var wasMoving: Boolean = false
    @Volatile
    private var joystickOwnedMovement: Boolean = false
    @Volatile
    private var joystickToken: Long = 0L
    @Volatile
    private var speedIndex: Int = 0
    private var collapsed: Boolean = false

    private lateinit var expandedContainer: LinearLayout
    private lateinit var collapsedPill: TextView
    private lateinit var speedChip: TextView
    private lateinit var routeChip: TextView
    private lateinit var padView: JoystickPadView

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WindowManager::class.java)
        createNotificationChannel()
        val fgOk = runCatching { startAsForeground() }.onFailure { err ->
            _serviceError.value = "前台服务启动失败: ${err.message ?: err.javaClass.simpleName}"
            activeInstance = null
            _isRunning.value = false
            stopSelf()
        }.isSuccess
        if (!fgOk) return

        if (!Settings.canDrawOverlays(this)) {
            _serviceError.value = "未授予悬浮窗权限"
            activeInstance = null
            _isRunning.value = false
            stopSelf()
            return
        }
        syncSpeedIndexFromRepo(AeroLocRepository.routeSpeedMps.value)
        if (!setupOverlayWindow()) {
            activeInstance = null
            _isRunning.value = false
            stopSelf()
            return
        }
        startMovementLoop()
        observePreferences()
        activeInstance = this
        _serviceError.value = null
        _isRunning.value = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        activeInstance = null
        _isRunning.value = false
        stopMovement(resetSpeedIfOwned = true)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        _isRunning.value = false
        stopMovement(resetSpeedIfOwned = true)
        moveLoopJob?.cancel()
        AeroLocRepository.flushLocalConfigNow()
        serviceScope.cancel()
        rootView?.let { runCatching { windowManager.removeView(it) } }
        rootView = null
        super.onDestroy()
    }

    /**
     * Synchronously acquires JOYSTICK ownership via [MovementArbiter], immediately invalidating
     * any active RouteSimulator token before asynchronously requesting RouteSimulator pause.
     */
    private fun acquireJoystickOwnership() {
        if (!MovementArbiter.isOwner(MovementOwner.JOYSTICK, joystickToken)) {
            joystickToken = MovementArbiter.acquire(MovementOwner.JOYSTICK)
        }
        joystickOwnedMovement = true
        RouteSimulator.pauseIfRunning()
    }

    /**
     * Idempotent movement reset & ownership release.
     * Only zeroes speed if this joystick actively owned movement AND RouteSimulator is not running.
     */
    private fun stopMovement(resetSpeedIfOwned: Boolean) {
        stickX = 0f
        stickY = 0f
        stickMagnitude = 0f
        wasMoving = false
        if (::padView.isInitialized) {
            padView.post { padView.resetKnobVisual() }
        }
        val owned = joystickOwnedMovement
        joystickOwnedMovement = false
        val released = MovementArbiter.release(MovementOwner.JOYSTICK, joystickToken)
        if (resetSpeedIfOwned && (owned || released) && !RouteSimulator.state.value.isRunning) {
            val cfg = AeroLocRepository.config.value
            AeroLocRepository.updateLiveCoordinates(
                latitude = cfg.latitude,
                longitude = cfg.longitude,
                speed = 0f,
                forceLocalFlush = true
            )
        }
    }

    private fun syncSpeedIndexFromRepo(speedMps: Float) {
        val matched = SpeedPreset.entries.indexOfFirst { abs(it.speedMps - speedMps) < 0.3f }
        if (matched >= 0) {
            speedIndex = matched
        }
    }

    private fun startAsForeground() {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, JoystickOverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("AeroLoc 虚拟摇杆运行中")
            .setContentText("拖动悬浮摇杆实时移动坐标，点此返回控制台")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "关闭悬浮窗", stopIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "AeroLoc 悬浮摇杆服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持虚拟定位悬浮摇杆与轨迹模拟稳定运行"
        }
        nm.createNotificationChannel(channel)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupOverlayWindow(): Boolean {
        val dp = { value: Float ->
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics).toInt()
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        // Frosted Obsidian instrument panel background (#E6141716 + #29FFFFFF hairline rim)
        val glassBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(22f).toFloat()
            setColor(Color.parseColor("#E6141716"))
            setStroke(dp(1f).coerceAtLeast(1), Color.parseColor("#29FFFFFF"))
        }

        expandedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = glassBg
            setPadding(dp(12f), dp(8f), dp(12f), dp(10f))
        }

        // Header drag handle row
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4f), dp(2f), dp(4f), dp(6f))
        }

        val titleView = TextView(this).apply {
            text = "AeroLoc"
            setTextColor(Color.parseColor("#F1F3F2"))
            textSize = 12f
            setPadding(dp(4f), 0, dp(10f), 0)
        }

        val collapseBtn = makePillButton("收起") { toggleCollapse(true) }
        val closeBtn = makePillButton("✕") { stopSelf() }

        headerRow.addView(titleView)
        headerRow.addView(collapseBtn)
        headerRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(4f), 1) })
        headerRow.addView(closeBtn)

        // Joystick 360 pad
        val padSizePx = dp(AeroLocRepository.joystickSizeDp.value)
        padView = JoystickPadView(
            context = this,
            onVectorChanged = { x, y, mag, bearing ->
                stickX = x
                stickY = y
                stickMagnitude = mag
                stickBearingDeg = bearing
                if (mag > DEADZONE) {
                    // Synchronously grab movement ownership on first drag before RouteSimulator can emit
                    acquireJoystickOwnership()
                }
            },
            onReleasedOrDetached = {
                stopMovement(resetSpeedIfOwned = true)
            }
        ).apply {
            layoutParams = LinearLayout.LayoutParams(padSizePx, padSizePx)
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    stopMovement(resetSpeedIfOwned = true)
                }
            })
        }

        // Bottom controls row: Speed mode + Route play/pause
        val controlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8f), 0, 0)
        }

        speedChip = makePillButton(formatSpeedLabel(AeroLocRepository.routeSpeedMps.value)) {
            val nextIdx = (speedIndex + 1) % SpeedPreset.entries.size
            speedIndex = nextIdx
            val nextSpeed = SpeedPreset.entries[nextIdx].speedMps
            AeroLocRepository.setRouteSpeedMps(nextSpeed)
            speedChip.text = formatSpeedLabel(nextSpeed)
        }

        routeChip = makePillButton("▶ 轨迹") {
            RouteSimulator.togglePause()
            updateRouteChipText()
        }

        controlsRow.addView(speedChip)
        controlsRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6f), 1) })
        controlsRow.addView(routeChip)

        expandedContainer.addView(headerRow)
        expandedContainer.addView(padView)
        expandedContainer.addView(controlsRow)

        // Collapsed Frosted Obsidian pill with COUI Blue accent rim
        val pillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999f).toFloat()
            setColor(Color.parseColor("#E6141716"))
            setStroke(dp(1f).coerceAtLeast(1), Color.parseColor("#802B8EFF"))
        }
        collapsedPill = TextView(this).apply {
            text = "◎ 摇杆"
            setTextColor(Color.parseColor("#F1F3F2"))
            textSize = 13f
            background = pillBg
            setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
            visibility = View.GONE
            setOnClickListener { toggleCollapse(false) }
        }

        container.addView(expandedContainer)
        container.addView(collapsedPill)
        container.alpha = AeroLocRepository.joystickOpacity.value

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(24f)
            y = dp(180f)
        }
        layoutParams = params

        attachDragListener(headerRow, params, container)
        attachDragListener(collapsedPill, params, container, clickFallback = { toggleCollapse(false) })

        return runCatching {
            windowManager.addView(container, params)
            rootView = container
            true
        }.onFailure { err ->
            _serviceError.value = "悬浮窗挂载失败: ${err.message ?: err.javaClass.simpleName}"
            rootView = null
        }.getOrDefault(false)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragListener(
        target: View,
        params: WindowManager.LayoutParams,
        windowRoot: View,
        clickFallback: (() -> Unit)? = null
    ) {
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false
        target.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (hypot(dx.toDouble(), dy.toDouble()) > 6.0) moved = true
                    params.x = initX + dx
                    params.y = initY + dy
                    runCatching { windowManager.updateViewLayout(windowRoot, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) clickFallback?.invoke()
                    true
                }
                else -> false
            }
        }
    }

    private fun makePillButton(label: String, onClick: () -> Unit): TextView {
        val dp = { v: Float ->
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()
        }
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999f).toFloat()
            setColor(Color.parseColor("#24FFFFFF"))
            setStroke(1, Color.parseColor("#29FFFFFF"))
        }
        return TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#F1F3F2"))
            textSize = 11f
            background = bg
            setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
            setOnClickListener { onClick() }
        }
    }

    private fun toggleCollapse(isCollapsed: Boolean) {
        if (isCollapsed) {
            stopMovement(resetSpeedIfOwned = true)
        }
        collapsed = isCollapsed
        expandedContainer.visibility = if (isCollapsed) View.GONE else View.VISIBLE
        collapsedPill.visibility = if (isCollapsed) View.VISIBLE else View.GONE
    }

    private fun formatSpeedLabel(speedMps: Float): String {
        val matched = SpeedPreset.entries.firstOrNull { abs(it.speedMps - speedMps) < 0.3f }
        return if (matched != null) {
            "${matched.label} ${matched.speedMps}m/s"
        } else {
            String.format(Locale.US, "%.1fm/s", speedMps)
        }
    }

    private fun updateRouteChipText() {
        val st = RouteSimulator.state.value
        routeChip.text = when {
            st.isRunning && !st.isPaused -> "⏸ 暂停"
            st.isRunning && st.isPaused -> "▶ 继续"
            else -> "▶ 轨迹"
        }
    }

    private fun observePreferences() {
        serviceScope.launch {
            AeroLocRepository.joystickOpacity.collect { alpha ->
                rootView?.alpha = alpha
            }
        }
        serviceScope.launch {
            AeroLocRepository.joystickSizeDp.collect { sizeDp ->
                val px = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    sizeDp,
                    resources.displayMetrics
                ).toInt()
                if (::padView.isInitialized) {
                    padView.layoutParams = LinearLayout.LayoutParams(px, px)
                }
            }
        }
        serviceScope.launch {
            AeroLocRepository.routeSpeedMps.collect { speed ->
                syncSpeedIndexFromRepo(speed)
                if (::speedChip.isInitialized) {
                    speedChip.text = formatSpeedLabel(speed)
                }
            }
        }
        serviceScope.launch {
            RouteSimulator.state.collect {
                if (::routeChip.isInitialized) updateRouteChipText()
            }
        }
    }

    private fun startMovementLoop() {
        moveLoopJob = serviceScope.launch(Dispatchers.Default) {
            val tickMs = 500L
            while (isActive) {
                val mag = stickMagnitude
                if (mag > DEADZONE) {
                    acquireJoystickOwnership()
                    val myToken = joystickToken
                    wasMoving = true

                    val cfg = AeroLocRepository.config.value
                    if (!cfg.enabled) {
                        AeroLocRepository.updateConfig { it.copy(enabled = true) }
                    }
                    val speedMps = AeroLocRepository.routeSpeedMps.value.coerceAtLeast(0.5f) * mag
                    val distMeters = speedMps * (tickMs / 1000.0)
                    val bearing = stickBearingDeg
                    val next = CoordTransform.destinationPoint(
                        cfg.latitude,
                        cfg.longitude,
                        bearing.toDouble(),
                        distMeters
                    )
                    if (MovementArbiter.isOwner(MovementOwner.JOYSTICK, myToken)) {
                        AeroLocRepository.updateLiveCoordinates(
                            latitude = next.lat,
                            longitude = next.lng,
                            speed = speedMps,
                            bearing = bearing
                        )
                    }
                } else if (wasMoving) {
                    stopMovement(resetSpeedIfOwned = true)
                }
                delay(tickMs)
            }
        }
    }

    /**
     * Custom 360-degree Frosted Obsidian & COUI Blue circular thumbstick view.
     */
    private class JoystickPadView(
        context: Context,
        private val onVectorChanged: (x: Float, y: Float, magnitude: Float, bearingDeg: Float) -> Unit,
        private val onReleasedOrDetached: () -> Unit
    ) : View(context) {

        private var knobX = 0f
        private var knobY = 0f
        private var active = false

        private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1AFFFFFF")
            style = Paint.Style.FILL
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#592B8EFF")
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
        }
        private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#29FFFFFF")
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
        }
        private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E62B8EFF")
            style = Paint.Style.FILL
        }
        private val knobBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F1F3F2")
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }

        fun resetKnobVisual() {
            active = false
            knobX = 0f
            knobY = 0f
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val radius = min(cx, cy) - 10f
            val knobRadius = radius * 0.34f

            canvas.drawCircle(cx, cy, radius, basePaint)
            canvas.drawCircle(cx, cy, radius, ringPaint)
            canvas.drawLine(cx - radius * 0.7f, cy, cx + radius * 0.7f, cy, crossPaint)
            canvas.drawLine(cx, cy - radius * 0.7f, cx, cy + radius * 0.7f, crossPaint)

            val drawX = if (active) cx + knobX else cx
            val drawY = if (active) cy + knobY else cy
            canvas.drawCircle(drawX, drawY, knobRadius, knobPaint)
            canvas.drawCircle(drawX, drawY, knobRadius, knobBorderPaint)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val cx = width / 2f
            val cy = height / 2f
            val maxDist = ((min(cx, cy) - 10f) * 0.66f).coerceAtLeast(1f)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    active = true
                    val dx = event.x - cx
                    val dy = event.y - cy
                    val dist = hypot(dx, dy)
                    val clampedDist = min(dist, maxDist)
                    val ratio = if (dist > 0.001f) clampedDist / dist else 0f
                    knobX = dx * ratio
                    knobY = dy * ratio

                    val normX = (knobX / maxDist).coerceIn(-1f, 1f)
                    val normY = (knobY / maxDist).coerceIn(-1f, 1f)
                    val bearing = ((Math.toDegrees(atan2(dx.toDouble(), -dy.toDouble())) + 360.0) % 360.0).toFloat()
                    val magnitude = (clampedDist / maxDist).coerceIn(0f, 1f)
                    onVectorChanged(normX, normY, magnitude, bearing)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    resetKnobVisual()
                    onReleasedOrDetached()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
