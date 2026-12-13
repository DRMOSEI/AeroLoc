package io.github.aeroloc.xposed.engine

import io.github.aeroloc.xposed.data.AeroLocRepository
import io.github.aeroloc.xposed.model.CoordTransform
import io.github.aeroloc.xposed.model.CoordValidator
import io.github.aeroloc.xposed.model.LoopMode
import io.github.aeroloc.xposed.model.RouteState
import io.github.aeroloc.xposed.model.RouteWaypoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicLong

typealias RouteCoordinateSink = (
    latitude: Double,
    longitude: Double,
    speed: Float,
    bearing: Float,
    forceLocalFlush: Boolean
) -> Unit

object RouteSimulator {
    private val simExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "AeroLoc-RouteSim").apply { isDaemon = true }
    }
    private val simDispatcher = simExecutor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + simDispatcher)

    private val generation = AtomicLong(0L)
    private var simJob: Job? = null

    @Volatile
    private var activeRouteToken: Long = 0L

    private val _state = MutableStateFlow(RouteState())
    val state: StateFlow<RouteState> = _state.asStateFlow()

    @Volatile
    internal var coordinateSink: RouteCoordinateSink = { lat, lng, speed, bearing, forceLocalFlush ->
        AeroLocRepository.updateLiveCoordinates(
            latitude = lat,
            longitude = lng,
            speed = speed,
            bearing = bearing,
            forceLocalFlush = forceLocalFlush
        )
    }

    @Volatile
    internal var enableMockIfNeeded: () -> Unit = {
        if (!AeroLocRepository.config.value.enabled) {
            AeroLocRepository.updateConfig { it.copy(enabled = true) }
        }
    }

    @Volatile
    internal var flushLocalConfig: () -> Unit = {
        AeroLocRepository.flushLocalConfigNow()
    }

    @Volatile
    internal var resetSpeedOnStop: () -> Unit = {
        AeroLocRepository.updateConfig { it.copy(speed = 0f) }
    }

    @Volatile
    internal var waypointsProvider: () -> List<RouteWaypoint> = {
        AeroLocRepository.waypoints.value
    }

    @Volatile
    internal var speedProvider: () -> Float = {
        AeroLocRepository.routeSpeedMps.value
    }

    @Volatile
    internal var loopModeProvider: () -> LoopMode = {
        AeroLocRepository.loopMode.value
    }

    @Volatile
    internal var tickMs: Long = 500L

    @Volatile
    internal var speedJitterEnabled: Boolean = true

    fun start(
        overrideWaypoints: List<RouteWaypoint>? = null,
        sink: RouteCoordinateSink? = null
    ) {
        scope.launch {
            startSerialized(overrideWaypoints, sink)
        }
    }

    fun pause() {
        scope.launch {
            val current = _state.value
            if (current.isRunning && !current.isPaused) {
                MovementArbiter.release(MovementOwner.ROUTE, activeRouteToken)
                _state.update { if (it.isRunning) it.copy(isPaused = true) else it }
                resetSpeedOnStop()
            }
        }
    }

    fun resume() {
        scope.launch {
            val current = _state.value
            if (current.isRunning && current.isPaused) {
                activeRouteToken = MovementArbiter.acquire(MovementOwner.ROUTE)
                _state.update { if (it.isRunning) it.copy(isPaused = false) else it }
            }
        }
    }

    fun pauseIfRunning() {
        scope.launch {
            val current = _state.value
            if (current.isRunning && !current.isPaused) {
                MovementArbiter.release(MovementOwner.ROUTE, activeRouteToken)
                _state.update { if (it.isRunning) it.copy(isPaused = true) else it }
                flushLocalConfig()
            }
        }
    }

    fun togglePause() {
        scope.launch {
            val current = _state.value
            if (!current.isRunning) {
                startSerialized(null, null)
            } else {
                val nextPaused = !current.isPaused
                if (nextPaused) {
                    MovementArbiter.release(MovementOwner.ROUTE, activeRouteToken)
                    _state.update { if (it.isRunning) it.copy(isPaused = true) else it }
                    resetSpeedOnStop()
                } else {
                    activeRouteToken = MovementArbiter.acquire(MovementOwner.ROUTE)
                    _state.update { if (it.isRunning) it.copy(isPaused = false) else it }
                }
            }
        }
    }

    fun stop() {
        // Increment generation and release movement ownership immediately so any in-flight tick aborts before emitting
        generation.incrementAndGet()
        MovementArbiter.release(MovementOwner.ROUTE, activeRouteToken)
        scope.launch {
            stopSerialized()
        }
    }

    private fun startSerialized(
        overrideWaypoints: List<RouteWaypoint>?,
        explicitSink: RouteCoordinateSink?
    ) {
        val current = _state.value
        if (overrideWaypoints == null && current.isRunning && current.isPaused) {
            activeRouteToken = MovementArbiter.acquire(MovementOwner.ROUTE)
            _state.update { if (it.isRunning) it.copy(isPaused = false) else it }
            return
        }

        // Freeze immutable waypoint snapshot at start(); never re-read live repository waypoints mid-flight
        val routeSnapshot = (overrideWaypoints ?: waypointsProvider())
            .filter { CoordValidator.isValidLat(it.latitude) && CoordValidator.isValidLng(it.longitude) }
            .toList()
        if (routeSnapshot.size < 2) return

        // Precompute all segment lengths & total distance ONCE at start() (zero per-tick Haversine / reversed() allocs)
        val segmentLengths = computeSegmentLengths(routeSnapshot)
        val totalDist = segmentLengths.sum()
        val segCount = segmentLengths.size

        // Stop any existing run cleanly and issue a new generation + movement ownership token
        simJob?.cancel()
        simJob = null
        val gen = generation.incrementAndGet()
        activeRouteToken = MovementArbiter.acquire(MovementOwner.ROUTE)

        enableMockIfNeeded()

        _state.value = RouteState(
            isRunning = true,
            isPaused = false,
            currentSegmentIndex = 0,
            progress = 0f,
            totalDistanceMeters = totalDist,
            traveledDistanceMeters = 0.0
        )

        simJob = scope.launch {
            var forward = true
            var segIdx = 0
            var distInSeg = 0.0
            var traveled = 0.0

            fun waypointAt(index: Int): RouteWaypoint {
                return if (forward) routeSnapshot[index] else routeSnapshot[segCount - index]
            }

            fun segmentLengthAt(index: Int): Double {
                return if (forward) segmentLengths[index] else segmentLengths[segCount - 1 - index]
            }

            while (isActive && gen == generation.get()) {
                if (_state.value.isPaused) {
                    delay(minOf(200L, tickMs.coerceAtLeast(10L)))
                    continue
                }

                val myToken = activeRouteToken
                if (!MovementArbiter.isOwner(MovementOwner.ROUTE, myToken)) {
                    // Joystick synchronously acquired ownership; wait without emitting until paused or re-acquired
                    delay(minOf(100L, tickMs.coerceAtLeast(10L)))
                    continue
                }

                if (segIdx >= segCount) {
                    when (loopModeProvider()) {
                        LoopMode.ONCE -> {
                            if (gen != generation.get() || !isActive) break
                            if (_state.value.isPaused) {
                                delay(minOf(200L, tickMs.coerceAtLeast(10L)))
                                continue
                            }
                            if (!MovementArbiter.isOwner(MovementOwner.ROUTE, myToken)) {
                                delay(minOf(100L, tickMs.coerceAtLeast(10L)))
                                continue
                            }
                            val last = waypointAt(segCount)
                            (explicitSink ?: coordinateSink)(last.latitude, last.longitude, 0f, 0f, true)
                            MovementArbiter.release(MovementOwner.ROUTE, myToken)
                            _state.update { cur ->
                                if (gen != generation.get() || !cur.isRunning) {
                                    cur
                                } else {
                                    cur.copy(
                                        isRunning = false,
                                        isPaused = false,
                                        currentSegmentIndex = segCount,
                                        progress = 1f,
                                        totalDistanceMeters = totalDist,
                                        traveledDistanceMeters = totalDist
                                    )
                                }
                            }
                            break
                        }
                        LoopMode.LOOP -> {
                            segIdx = 0
                            distInSeg = 0.0
                            traveled = 0.0
                            continue
                        }
                        LoopMode.PING_PONG -> {
                            forward = !forward
                            segIdx = 0
                            distInSeg = 0.0
                            traveled = 0.0
                            continue
                        }
                    }
                }

                val stepTickMs = tickMs.coerceAtLeast(10L)
                val baseSpeed = CoordValidator.sanitizeSpeed(speedProvider(), 1.4f).coerceAtLeast(0.5f)
                val jitterFactor = if (speedJitterEnabled) {
                    1.0f + (ThreadLocalRandom.current().nextFloat() - 0.5f) * 0.16f
                } else {
                    1.0f
                }
                val actualSpeed = (baseSpeed * jitterFactor).coerceAtLeast(0.3f)
                val stepMeters = actualSpeed * (stepTickMs / 1000.0)

                distInSeg += stepMeters
                traveled += stepMeters

                while (segIdx < segCount) {
                    val segLen = segmentLengthAt(segIdx)
                    if (segLen <= 0.1) {
                        segIdx++
                    } else if (distInSeg >= segLen) {
                        distInSeg -= segLen
                        segIdx++
                    } else {
                        break
                    }
                }

                // Re-verify generation, active state, pause flag, and MovementArbiter ownership right before emitting
                if (gen != generation.get() || !isActive || _state.value.isPaused ||
                    !MovementArbiter.isOwner(MovementOwner.ROUTE, myToken)
                ) {
                    continue
                }

                if (segIdx >= segCount) {
                    val last = waypointAt(segCount)
                    val prev = waypointAt(segCount - 1)
                    val endBearing = CoordTransform.bearingDegrees(prev.latitude, prev.longitude, last.latitude, last.longitude)
                    (explicitSink ?: coordinateSink)(last.latitude, last.longitude, actualSpeed, endBearing, false)
                } else {
                    val p1 = waypointAt(segIdx)
                    val p2 = waypointAt(segIdx + 1)
                    val bearing = CoordTransform.bearingDegrees(p1.latitude, p1.longitude, p2.latitude, p2.longitude)
                    val curPos = CoordTransform.destinationPoint(
                        lat = p1.latitude,
                        lng = p1.longitude,
                        bearingDeg = bearing.toDouble(),
                        distanceMeters = distInSeg
                    )
                    (explicitSink ?: coordinateSink)(curPos.lat, curPos.lng, actualSpeed, bearing, false)
                }

                val progress = if (totalDist > 0.1) (traveled / totalDist).toFloat().coerceIn(0f, 1f) else 0f
                val clampedSeg = segIdx.coerceAtMost(segCount)
                val clampedTraveled = traveled.coerceAtMost(totalDist)

                _state.update { cur ->
                    if (gen != generation.get() || !cur.isRunning || cur.isPaused) {
                        cur
                    } else {
                        cur.copy(
                            currentSegmentIndex = clampedSeg,
                            progress = progress,
                            totalDistanceMeters = totalDist,
                            traveledDistanceMeters = clampedTraveled
                        )
                    }
                }
                delay(stepTickMs)
            }
        }
    }

    private fun stopSerialized() {
        simJob?.cancel()
        simJob = null
        MovementArbiter.release(MovementOwner.ROUTE, activeRouteToken)
        if (_state.value.isRunning) {
            resetSpeedOnStop()
        }
        _state.value = RouteState()
    }

    internal fun computeSegmentLengths(waypoints: List<RouteWaypoint>): DoubleArray {
        if (waypoints.size < 2) return DoubleArray(0)
        return DoubleArray(waypoints.size - 1) { i ->
            CoordTransform.haversineMeters(
                waypoints[i].latitude, waypoints[i].longitude,
                waypoints[i + 1].latitude, waypoints[i + 1].longitude
            )
        }
    }

    fun computeTotalDistance(points: List<Pair<Double, Double>>): Double {
        if (points.size < 2) return 0.0
        var sum = 0.0
        for (i in 0 until points.size - 1) {
            sum += CoordTransform.haversineMeters(
                points[i].first, points[i].second,
                points[i + 1].first, points[i + 1].second
            )
        }
        return sum
    }

    /**
     * Test helper: waits until all queued commands on the single-threaded simulator dispatcher have executed.
     */
    internal fun awaitPendingCommands() {
        runBlocking(simDispatcher) { }
    }

    /**
     * Test helper: stops any active run and restores default production callbacks.
     */
    internal fun resetDefaultsForTesting() {
        stop()
        awaitPendingCommands()
        MovementArbiter.reset()
        coordinateSink = { lat, lng, speed, bearing, forceLocalFlush ->
            AeroLocRepository.updateLiveCoordinates(
                latitude = lat,
                longitude = lng,
                speed = speed,
                bearing = bearing,
                forceLocalFlush = forceLocalFlush
            )
        }
        enableMockIfNeeded = {
            if (!AeroLocRepository.config.value.enabled) {
                AeroLocRepository.updateConfig { it.copy(enabled = true) }
            }
        }
        flushLocalConfig = { AeroLocRepository.flushLocalConfigNow() }
        resetSpeedOnStop = { AeroLocRepository.updateConfig { it.copy(speed = 0f) } }
        waypointsProvider = { AeroLocRepository.waypoints.value }
        speedProvider = { AeroLocRepository.routeSpeedMps.value }
        loopModeProvider = { AeroLocRepository.loopMode.value }
        tickMs = 500L
        speedJitterEnabled = true
    }
}
