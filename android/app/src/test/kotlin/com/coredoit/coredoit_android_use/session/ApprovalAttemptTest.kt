package com.coredoit.coredoit_android_use.session

import org.junit.Assert.*
import org.junit.Test

class ApprovalAttemptTest {
    private var now = 0L
    private val events = mutableListOf<String>()
    private val attempt = ApprovalAttempt({ now }) { events.add(it) }

    @Test fun distinguishesMissingWindowFocusAndNoResponse() {
        for (phase in 0..2) {
            val a = ApprovalAttempt({ now }) {}
            if (phase > 0) a.shown()
            if (phase > 1) a.focused()
            now += 30_000
            assertNull(a.await())
            assertEquals(listOf("display_timeout", "focus_timeout", "approval_timeout")[phase], a.state)
            assertFalse(a.beginStart())
            assertFalse(a.grant("late"))
        }
    }

    @Test fun lastMillisecondTapGetsSeparateStartupBudget() {
        attempt.shown()
        attempt.focused()
        now = 29_999
        assertTrue(attempt.beginStart())
        now += 3_999
        assertTrue(attempt.grant("secret"))
        assertEquals("secret", attempt.await())
        assertEquals(listOf("requested", "shown", "waiting", "starting", "granted"), events)
    }

    @Test fun lateStartupDoesNotGrant() {
        attempt.shown()
        attempt.focused()
        assertTrue(attempt.beginStart())
        now += 4_000
        assertFalse(attempt.grant("late"))
        assertNull(attempt.await())
        assertEquals("start_timeout", attempt.state)
    }

    @Test fun declineAndDismissCannotBeOverwritten() {
        attempt.shown()
        attempt.focused()
        attempt.fail("declined")
        attempt.fail("dismissed")
        assertFalse(attempt.beginStart())
        assertFalse(attempt.grant("late"))
        assertNull(attempt.await())
        assertEquals("declined", attempt.state)
    }

    @Test fun extendedWindowShowsRemainingSecondsAndExpiresExactlyOnce() {
        val a = ApprovalAttempt({ now }, extended = true) {}
        a.shown()
        a.focused()
        assertEquals(45L, a.remainingSeconds())
        now = 30_000
        assertEquals(15L, a.remainingSeconds())
        now = 44_999
        assertEquals(1L, a.remainingSeconds())
        now++
        assertEquals(0L, a.remainingSeconds())
        assertFalse(a.beginStart())
        assertNull(a.await())
        assertEquals("approval_timeout", a.state)
    }
}
