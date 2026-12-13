package io.github.aeroloc.xposed.engine

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class MovementOwner {
    NONE,
    JOYSTICK,
    ROUTE
}

/**
 * Synchronous movement ownership arbiter preventing dual-writer races between
 * [JoystickOverlayService] and [RouteSimulator].
 */
object MovementArbiter {
    private val ownerRef = AtomicReference(MovementOwner.NONE)
    private val tokenGen = AtomicLong(0L)

    val currentOwner: MovementOwner
        get() = ownerRef.get()

    val currentToken: Long
        get() = tokenGen.get()

    /**
     * Synchronously acquires ownership for [owner], atomically invalidating any previous owner's token.
     */
    @Synchronized
    fun acquire(owner: MovementOwner): Long {
        val nextToken = tokenGen.incrementAndGet()
        ownerRef.set(owner)
        return nextToken
    }

    /**
     * Returns true iff [owner] currently holds ownership with the exact [token].
     */
    fun isOwner(owner: MovementOwner, token: Long): Boolean {
        return ownerRef.get() == owner && tokenGen.get() == token
    }

    /**
     * Releases ownership back to [MovementOwner.NONE] only if [owner] and [token] still match.
     */
    @Synchronized
    fun release(owner: MovementOwner, token: Long): Boolean {
        if (ownerRef.get() == owner && tokenGen.get() == token) {
            ownerRef.set(MovementOwner.NONE)
            tokenGen.incrementAndGet()
            return true
        }
        return false
    }

    /**
     * Resets ownership state to [MovementOwner.NONE] (for tests or clean shutdown).
     */
    @Synchronized
    fun reset() {
        ownerRef.set(MovementOwner.NONE)
        tokenGen.incrementAndGet()
    }
}
