package io.github.aeroloc.xposed

import io.github.aeroloc.xposed.engine.MovementArbiter
import io.github.aeroloc.xposed.engine.MovementOwner
import io.github.aeroloc.xposed.engine.RouteSimulator
import io.github.aeroloc.xposed.model.CoordTransform
import io.github.aeroloc.xposed.model.LoopMode
import io.github.aeroloc.xposed.model.RouteWaypoint
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RouteSimulatorTest {

    private data class EmittedPoint(
        val lat: Double,
        val lng: Double,
        val speed: Float,
        val bearing: Float,
        val flush: Boolean
    )

    private val emitted = CopyOnWriteArrayList<EmittedPoint>()
    private var liveWaypoints = listOf<RouteWaypoint>()
    private var liveSpeed = 20.0f
    private var liveLoopMode = LoopMode.ONCE

    @Before
    fun setUp() {
        emitted.clear()
        RouteSimulator.resetDefaultsForTesting()
        RouteSimulator.enableMockIfNeeded = {}
        RouteSimulator.flushLocalConfig = {}
        RouteSimulator.resetSpeedOnStop = {}
        RouteSimulator.waypointsProvider = { liveWaypoints }
        RouteSimulator.speedProvider = { liveSpeed }
        RouteSimulator.loopModeProvider = { liveLoopMode }
        RouteSimulator.tickMs = 25L
        RouteSimulator.speedJitterEnabled = false
        RouteSimulator.coordinateSink = { lat, lng, spd, brg, flush ->
            emitted.add(EmittedPoint(lat, lng, spd, brg, flush))
        }
    }

    @After
    fun tearDown() {
        RouteSimulator.resetDefaultsForTesting()
    }

    @Test
    fun computeSegmentLengths_matchesHaversineAndTotalDistance() {
        val wps = listOf(
            RouteWaypoint("1", 39.9000, 116.4000, "A"),
            RouteWaypoint("2", 39.9010, 116.4000, "B"),
            RouteWaypoint("3", 39.9010, 116.4015, "C")
        )
        val lengths = RouteSimulator.computeSegmentLengths(wps)
        assertEquals(2, lengths.size)
        val expected0 = CoordTransform.haversineMeters(39.9000, 116.4000, 39.9010, 116.4000)
        val expected1 = CoordTransform.haversineMeters(39.9010, 116.4000, 39.9010, 116.4015)
        assertEquals(expected0, lengths[0], 1e-6)
        assertEquals(expected1, lengths[1], 1e-6)
        assertEquals(
            RouteSimulator.computeTotalDistance(wps.map { it.latitude to it.longitude }),
            lengths.sum(),
            1e-6
        )
    }

    @Test
    fun immutableRouteSnapshot_ignoresMidFlightWaypointMutations_andOnceTerminatesCleanly() {
        val wp1 = RouteWaypoint("1", 39.9000, 116.4000, "A")
        val wp2 = RouteWaypoint("2", 39.9005, 116.4000, "B") // ~55.6m north
        liveWaypoints = listOf(wp1, wp2)
        liveSpeed = 40.0f
        liveLoopMode = LoopMode.ONCE

        val doneLatch = CountDownLatch(1)
        RouteSimulator.coordinateSink = { lat, lng, spd, brg, flush ->
            emitted.add(EmittedPoint(lat, lng, spd, brg, flush))
            if (flush && spd == 0f) doneLatch.countDown()
        }

        RouteSimulator.start()
        RouteSimulator.awaitPendingCommands()

        // Mutate liveWaypoints mid-flight to an empty list — active simulation MUST finish on its frozen snapshot
        liveWaypoints = emptyList()

        assertTrue("Route should complete on frozen snapshot", doneLatch.await(3, TimeUnit.SECONDS))
        Thread.sleep(100L)
        val finalCount = emitted.size
        val last = emitted.last()
        assertEquals(wp2.latitude, last.lat, 1e-5)
        assertEquals(wp2.longitude, last.lng, 1e-5)
        assertEquals(0f, last.speed, 1e-5f)
        assertTrue(last.flush)
        assertFalse("ONCE mode should terminate cleanly with isRunning=false", RouteSimulator.state.value.isRunning)
        assertEquals(1f, RouteSimulator.state.value.progress, 1e-4f)

        Thread.sleep(100L)
        assertEquals("No extra ticks should emit after ONCE completion", finalCount, emitted.size)
    }

    @Test
    fun pingPongMode_reversesDirectionWithoutAllocatingReversedList() {
        val wp1 = RouteWaypoint("1", 39.9000, 116.4000, "A")
        val wp2 = RouteWaypoint("2", 39.9003, 116.4000, "B") // ~33.4m north (bearing ~0 deg)
        liveWaypoints = listOf(wp1, wp2)
        liveSpeed = 40.0f
        liveLoopMode = LoopMode.PING_PONG

        val sawNorth = CountDownLatch(1)
        val sawSouth = CountDownLatch(1)
        RouteSimulator.coordinateSink = { lat, lng, spd, brg, flush ->
            emitted.add(EmittedPoint(lat, lng, spd, brg, flush))
            if (brg < 30f || brg > 330f) {
                sawNorth.countDown()
            } else if (brg in 150f..210f) {
                sawSouth.countDown()
            }
        }

        RouteSimulator.start()
        assertTrue("Should travel north on initial leg", sawNorth.await(2, TimeUnit.SECONDS))
        assertTrue("Should flip direction south on PING_PONG return leg", sawSouth.await(3, TimeUnit.SECONDS))
        RouteSimulator.stop()
        RouteSimulator.awaitPendingCommands()
    }

    @Test
    fun movementArbiter_joystickTakeoverImmediatelySuppressesRouteEmissions() {
        val wp1 = RouteWaypoint("1", 39.9000, 116.4000, "A")
        val wp2 = RouteWaypoint("2", 39.9200, 116.4000, "B")
        liveWaypoints = listOf(wp1, wp2)
        liveSpeed = 5.0f
        liveLoopMode = LoopMode.LOOP

        val firstTick = CountDownLatch(1)
        RouteSimulator.coordinateSink = { lat, lng, spd, brg, flush ->
            emitted.add(EmittedPoint(lat, lng, spd, brg, flush))
            firstTick.countDown()
        }

        RouteSimulator.start()
        assertTrue(firstTick.await(2, TimeUnit.SECONDS))

        // Joystick synchronously acquires ownership WITHOUT even calling RouteSimulator.pause() yet
        val joystickToken = MovementArbiter.acquire(MovementOwner.JOYSTICK)
        Thread.sleep(60L) // allow any in-flight tick to observe invalidation
        val countAfterTakeover = emitted.size

        Thread.sleep(120L)
        assertEquals(
            "RouteSimulator must not emit once JOYSTICK holds MovementArbiter ownership",
            countAfterTakeover,
            emitted.size
        )
        assertTrue(MovementArbiter.isOwner(MovementOwner.JOYSTICK, joystickToken))
    }

    @Test
    fun generationToken_preventsStaleTicksAfterStop() {
        val wp1 = RouteWaypoint("1", 39.9000, 116.4000, "A")
        val wp2 = RouteWaypoint("2", 39.9100, 116.4000, "B") // ~1.1km
        liveWaypoints = listOf(wp1, wp2)
        liveSpeed = 5.0f
        liveLoopMode = LoopMode.LOOP

        val firstTick = CountDownLatch(1)
        RouteSimulator.coordinateSink = { lat, lng, spd, brg, flush ->
            emitted.add(EmittedPoint(lat, lng, spd, brg, flush))
            firstTick.countDown()
        }

        RouteSimulator.start()
        assertTrue(firstTick.await(2, TimeUnit.SECONDS))

        RouteSimulator.stop()
        RouteSimulator.awaitPendingCommands()
        val countAfterStop = emitted.size

        // Wait several tick intervals and verify zero stale emissions occurred after stop()
        Thread.sleep(150L)
        assertEquals("No stale ticks should emit after stop()", countAfterStop, emitted.size)
        assertFalse(RouteSimulator.state.value.isRunning)
        assertFalse(RouteSimulator.state.value.isPaused)
    }

    @Test
    fun pauseAndResume_preservesPausedStateWithoutOverwrite() {
        val wp1 = RouteWaypoint("1", 39.9000, 116.4000, "A")
        val wp2 = RouteWaypoint("2", 39.9200, 116.4000, "B")
        liveWaypoints = listOf(wp1, wp2)
        liveSpeed = 5.0f
        liveLoopMode = LoopMode.LOOP

        val firstTick = CountDownLatch(1)
        RouteSimulator.coordinateSink = { lat, lng, spd, brg, flush ->
            emitted.add(EmittedPoint(lat, lng, spd, brg, flush))
            firstTick.countDown()
        }

        RouteSimulator.start()
        assertTrue(firstTick.await(2, TimeUnit.SECONDS))

        RouteSimulator.pause()
        RouteSimulator.awaitPendingCommands()
        assertTrue(RouteSimulator.state.value.isRunning)
        assertTrue(RouteSimulator.state.value.isPaused)

        val countWhilePaused = emitted.size
        Thread.sleep(120L)
        assertTrue("State must remain paused", RouteSimulator.state.value.isPaused)
        assertEquals("No ticks should emit while paused", countWhilePaused, emitted.size)

        val resumeTick = CountDownLatch(1)
        RouteSimulator.coordinateSink = { lat, lng, spd, brg, flush ->
            emitted.add(EmittedPoint(lat, lng, spd, brg, flush))
            resumeTick.countDown()
        }
        RouteSimulator.resume()
        RouteSimulator.awaitPendingCommands()
        assertFalse(RouteSimulator.state.value.isPaused)
        assertTrue("Simulation should resume emitting ticks", resumeTick.await(2, TimeUnit.SECONDS))
    }
}
