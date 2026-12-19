package com.coredoit.coredoit_android_use.session

import org.junit.Assert.*
import org.junit.Test

class SessionPreparationTest {
    private var now = 10L
    private val prep = SessionPreparation { now }

    @Test fun oneShotCannotBeUpgraded() {
        assertEquals("ready", prep.prepare("read", 1))
        assertEquals("busy", prep.prepare("control", 1))
        val req = checkNotNull(prep.take())
        assertFalse(req.control)
        assertTrue(prep.valid(req, 1))
        assertNull(prep.take())
    }

    @Test fun rejectsActiveChangedAndExpiredSessions() {
        assertEquals("session_active", prep.prepare("read", null))
        assertEquals("invalid_scope", prep.prepare("other", 1))
        assertNull(prep.take())
        assertEquals("ready", prep.prepare("control", 2))
        val req = checkNotNull(prep.take())
        assertTrue(req.control)
        assertFalse(prep.valid(req, null))
        assertFalse(prep.valid(req, 3))
        now += 59_999
        assertTrue(prep.valid(req, 2))
        now++
        assertFalse(prep.valid(req, 2))
    }
}
