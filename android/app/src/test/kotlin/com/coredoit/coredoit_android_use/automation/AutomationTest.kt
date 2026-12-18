package com.coredoit.coredoit_android_use.automation

import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime

class AutomationTest {
    @Test fun rejectsReplayAndOutOfRange() {
        val r = TaskRunner()
        var n = 0
        fun run(k: Int) = r.run("id", k, { true }) { n++; true }
        assertFalse(run(11))
        assertFalse(run(0))
        assertTrue(run(10))
        assertFalse(run(1))
        assertEquals(10, n)
    }

    @Test fun revokeAndFailedDeliveryStopImmediately() {
        val r = TaskRunner()
        var n = 0
        assertFalse(r.run("a", 5, { n < 2 }) { n++; true })
        assertFalse(r.run("b", 5, { true }) { n++; false })
        assertFalse(r.run("b", 1, { true }) { n++; true })
        assertEquals(3, n)
    }

    @Test fun interruptedAndReentrantCallsFail() {
        val r = TaskRunner()
        assertTrue(r.run("a", 1, { true }) {
            !r.run("b", 1, { true }) { true }
        })
        try {
            assertFalse(r.run("b", 2, { true }) { throw InterruptedException() })
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
    }

    @Test fun calendarSkipsPastOccurrences() {
        val now = ZonedDateTime.parse("2026-12-18T09:00:00+09:00[Asia/Seoul]")
        assertEquals(now.plusWeeks(1), Reminders.next(now, 9, 0, setOf(5)))
        assertEquals(now.plusDays(3), Reminders.next(now, 9, 0, setOf(1, 5)))
        assertEquals(now.plusMinutes(1), Reminders.next(now, 9, 1, setOf(5)))
        assertThrows(IllegalArgumentException::class.java) { Reminders.next(now, 9, 0, emptySet()) }
    }
}
