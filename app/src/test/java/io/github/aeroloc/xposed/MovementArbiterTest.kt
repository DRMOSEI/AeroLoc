package io.github.aeroloc.xposed

import io.github.aeroloc.xposed.engine.MovementArbiter
import io.github.aeroloc.xposed.engine.MovementOwner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MovementArbiterTest {

    @Before
    fun setUp() {
        MovementArbiter.reset()
    }

    @After
    fun tearDown() {
        MovementArbiter.reset()
    }

    @Test
    fun joystickAcquire_synchronouslyInvalidatesRouteToken() {
        val routeToken = MovementArbiter.acquire(MovementOwner.ROUTE)
        assertEquals(MovementOwner.ROUTE, MovementArbiter.currentOwner)
        assertTrue(MovementArbiter.isOwner(MovementOwner.ROUTE, routeToken))

        // Joystick grabs ownership synchronously before RouteSimulator pauses asynchronously
        val joystickToken = MovementArbiter.acquire(MovementOwner.JOYSTICK)
        assertEquals(MovementOwner.JOYSTICK, MovementArbiter.currentOwner)
        assertTrue(MovementArbiter.isOwner(MovementOwner.JOYSTICK, joystickToken))
        assertFalse("Old ROUTE token must be invalidated immediately", MovementArbiter.isOwner(MovementOwner.ROUTE, routeToken))

        // Stale ROUTE release must NOT clobber JOYSTICK ownership
        assertFalse(MovementArbiter.release(MovementOwner.ROUTE, routeToken))
        assertEquals(MovementOwner.JOYSTICK, MovementArbiter.currentOwner)
        assertTrue(MovementArbiter.isOwner(MovementOwner.JOYSTICK, joystickToken))

        // Valid JOYSTICK release returns ownership to NONE
        assertTrue(MovementArbiter.release(MovementOwner.JOYSTICK, joystickToken))
        assertEquals(MovementOwner.NONE, MovementArbiter.currentOwner)
        assertFalse(MovementArbiter.isOwner(MovementOwner.JOYSTICK, joystickToken))
    }

    @Test
    fun reAcquiringSameOwner_invalidatesPreviousToken() {
        val token1 = MovementArbiter.acquire(MovementOwner.ROUTE)
        val token2 = MovementArbiter.acquire(MovementOwner.ROUTE)
        assertTrue(token2 > token1)
        assertFalse(MovementArbiter.isOwner(MovementOwner.ROUTE, token1))
        assertTrue(MovementArbiter.isOwner(MovementOwner.ROUTE, token2))
    }
}
