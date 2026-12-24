package com.coredoit.coredoit_android_use.session

import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenHoldTest {
    private val seen = mutableListOf<Long>()
    private val hold = ScreenHold(object : ScreenHold.Lock {
        override fun acquire(ms: Long) { seen.add(ms) }
        override fun release() { seen.add(0) }
    })

    @Test fun screenIsHeldOnlyForTheTimeTheSessionHasLeft() {
        var now = 1_000L
        val sessions = SessionManager({ true }) { now }
        sessions.onChange = { hold.follow(if (it == null) 0 else sessions.remainingMs()) }
        sessions.start("app", true)
        sessions.stop()
        now += 5_000
        sessions.start("app", false)
        // Without a stop the lock ends by its own timeout, together with the grant.
        now += 600_000
        assertEquals(0L, sessions.remainingMs())
        assertEquals(listOf(600_000L, 0L, 600_000L), seen)
    }

    @Test fun neverLongerThanTheLongestWaitAndEndedSessionsRelease() {
        hold.follow(7_200_000)
        hold.follow(90_000_000)
        hold.follow(0)
        hold.follow(-1)
        assertEquals(listOf(7_200_000L, 7_200_000L, 0L, 0L), seen)
    }

    @Test fun aRefusedLockDoesNotBreakTheSession() {
        ScreenHold(object : ScreenHold.Lock {
            override fun acquire(ms: Long) = throw SecurityException()
            override fun release() = throw RuntimeException()
        }).run { follow(1); follow(0) }
    }
}
