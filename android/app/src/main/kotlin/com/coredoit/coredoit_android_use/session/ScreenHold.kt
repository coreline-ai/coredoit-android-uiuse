package com.coredoit.coredoit_android_use.session

/**
 * Stops the idle screen timeout from ending a session or private wait the owner started, for at most
 * the time it has left. It never wakes the screen, unlocks or extends anything: the power button still
 * turns the screen off, and that still ends the session.
 */
internal class ScreenHold(private val lock: Lock) {
    interface Lock {
        fun acquire(ms: Long)
        fun release()
    }

    /** Call when a session or wait starts (time left) or ends (0). A failure must not affect the session. */
    fun follow(remainingMs: Long) {
        runCatching {
            if (remainingMs > 0) lock.acquire(remainingMs.coerceAtMost(LIMIT)) else lock.release()
        }
    }

    companion object {
        /** The longest private wait the owner can choose. */
        const val LIMIT = 7_200_000L
    }
}
