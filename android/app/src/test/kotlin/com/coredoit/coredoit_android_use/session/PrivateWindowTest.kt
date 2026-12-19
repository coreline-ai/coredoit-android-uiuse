package com.coredoit.coredoit_android_use.session

import org.junit.Assert.*
import org.junit.Test

class PrivateWindowTest {
    private var now = 0L
    private val window = PrivateWindow("test.app", true) { now }

    @Test fun waitingWithoutConsentHasNoAccess() {
        assertTrue(window.open())
        assertNull(window.current())
        assertFalse(window.authorize(null))
        assertFalse(window.authorize("Bearer fake"))
    }

    @Test fun expiredGrantCannotBeRestoredByNewApproval() {
        val old = window.approve()!!
        val first = window.current()
        now = 599999
        assertTrue(window.authorize("Bearer $old"))
        now++
        assertTrue(window.open())
        assertNull(window.current())
        assertFalse(window.authorize("Bearer $old"))
        val fresh = window.approve()!!
        assertNotEquals(first, window.current())
        assertFalse(window.authorize("Bearer $old"))
        assertTrue(window.authorize("Bearer $fresh"))
    }

    @Test fun groupDeadlineCannotBeExtended() {
        val group = PrivateWindow("test.app", true, workflow = true) { now }
        now = 599999
        val token = group.approve()!!
        now++
        assertFalse(group.authorize("Bearer $token"))
        assertNull(group.approve())
    }

    @Test fun absoluteDeadlineTruncatesLastGrant() {
        now = 1799999
        val token = window.approve()!!
        assertTrue(window.authorize("Bearer $token"))
        now++
        assertFalse(window.authorize("Bearer $token"))
        assertNull(window.approve())
        assertFalse(window.open())
    }

    @Test fun replacingAndStoppingAreFinalForPriorTokens() {
        val first = window.approve()!!
        val second = window.approve()!!
        assertFalse(window.authorize("Bearer $first"))
        window.close()
        assertFalse(window.authorize("Bearer $second"))
        assertNull(window.approve())
        assertNull(window.current())
    }
}
