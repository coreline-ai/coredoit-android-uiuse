package com.coredoit.coredoit_android_use.session

import org.junit.Assert.*
import org.junit.Test

class SessionManagerTest {
    private var now = 1000L
    private val sessions = SessionManager({ it == "com.coredoit.fixture" }) { now }
    private val fixture = "com.coredoit.fixture"

    @Test fun lifetimeDoesNotRenewOnRead() {
        assertEquals(0L, sessions.remainingMs())
        sessions.start(fixture, false)
        assertEquals(600000L, sessions.remainingMs())
        now += 599999
        assertEquals(1L, sessions.remainingMs())
        now++
        assertEquals(0L, sessions.remainingMs())
        assertFalse(sessions.active)
    }

    @Test fun aLongerSessionEndsAtTheChosenTimeAndNoOtherLengthExists() {
        assertEquals(0L, sessions.totalMs)
        sessions.start(fixture, true, 30)
        assertEquals(1_800_000L, sessions.remainingMs())
        assertEquals(1_800_000L, sessions.totalMs)
        val auth = "Bearer ${sessions.token}"
        now += 1_799_999
        assertTrue(sessions.authorize(auth))
        now++
        assertFalse(sessions.authorize(auth))
        assertFalse(sessions.active)
        for (minutes in listOf(0, -10, 1, 11, 31, 60, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { sessions.start(fixture, true, minutes) }
            assertFalse(sessions.active)
        }
        assertEquals(30, SessionManager.MINUTES.max())
        // The next session is a short one again unless the owner chooses otherwise.
        sessions.start(fixture, true)
        assertEquals(600_000L, sessions.totalMs)
    }

    @Test fun historyIsBoundedAndAcceptsOnlyKnownNames() {
        val log = ActivityLog()
        repeat(24) { log.record("screen", ActivityLog.Result.OK) }
        log.record("type", ActivityLog.Result.DENIED)
        log.record("type secret", ActivityLog.Result.OK)
        assertEquals(20, log.recent().size)
        assertTrue(log.recent().first().endsWith("android_type 거부"))
        assertTrue(log.recent().last().endsWith("android_screen 성공"))
        assertTrue(ActivityLog().recent().isEmpty())
    }

    @Test fun processRestartRejectsPriorCredential() {
        sessions.start(fixture, true)
        val auth = "Bearer ${sessions.token}"
        val next = SessionManager({ it == "com.coredoit.fixture" }) { now }
        assertFalse(next.active)
        next.start(fixture, true)
        assertFalse(next.authorize(auth))
    }

    @Test fun onlyApprovedFixture() {
        sessions.start(fixture, true)
        assertThrows(IllegalArgumentException::class.java) {
            sessions.start("$fixture.other", true)
        }
        assertFalse(sessions.active)
        assertNull(sessions.token)
        assertFalse(sessions.control)
    }

    @Test fun newTargetDoesNotInheritControlOrToken() {
        val other = "example.app"
        val manager = SessionManager({ it == fixture || it == other }) { now }
        manager.start(fixture, true)
        val previous = "Bearer ${manager.token}"
        manager.start(other, false)
        assertEquals(other, manager.target)
        assertFalse(manager.control)
        assertFalse(manager.authorize(previous))
        assertTrue(manager.authorize("Bearer ${manager.token}"))
    }

    @Test fun requiresFullCredential() {
        assertFalse(sessions.authorize("Bearer null"))
        sessions.start(fixture, false)
        val token = requireNotNull(sessions.token)
        assertTrue(sessions.active)
        assertFalse(sessions.control)
        assertTrue(sessions.authorize("Bearer $token"))
        for (invalid in listOf(null, "", token, "Bearer ", "Basic $token", "Bearer $token!")) {
            assertFalse(sessions.authorize(invalid))
        }
    }

    @Test fun expiryIsAbsoluteAndIrreversible() {
        sessions.start(fixture, true)
        val auth = "Bearer ${sessions.token}"
        now += 599_999L
        assertTrue(sessions.authorize(auth))
        now++
        assertFalse(sessions.authorize(auth))
        assertFalse(sessions.active)
        assertFalse(sessions.control)
        now--
        assertNull(sessions.token)
    }

    @Test fun rotationAndStopRevokeOldTokens() {
        sessions.start(fixture, false)
        val old = "Bearer ${sessions.token}"
        sessions.start(fixture, true)
        assertTrue(sessions.control)
        assertFalse(sessions.authorize(old))
        val next = "Bearer ${sessions.token}"
        assertTrue(sessions.authorize(next))
        sessions.stop()
        sessions.stop()
        assertFalse(sessions.authorize(next))
        assertNull(sessions.token)
    }

    @Test fun startAndStopAreAnnouncedOnce() {
        val seen = mutableListOf<String?>()
        sessions.onChange = { seen.add(it) }
        sessions.stop()
        sessions.start(fixture, true)
        sessions.stop()
        sessions.stop()
        assertEquals(listOf<String?>(fixture, null), seen)
    }
}
