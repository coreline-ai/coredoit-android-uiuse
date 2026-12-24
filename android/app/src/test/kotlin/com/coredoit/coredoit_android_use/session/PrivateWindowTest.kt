package com.coredoit.coredoit_android_use.session

import org.junit.Assert.*
import org.junit.Test

class PrivateWindowTest {
    private var now = 0L
    private val window = PrivateWindow("test.app", true) { now }

    @Test fun approvalReopensTheSwitchedAppOnlyInsideTheAllowedSet() {
        val allowed = setOf("clock", "calculator")
        assertTrue(opensOnApproval("clock", "clock", true, allowed))
        // Reconnecting after android_switch_app: the prompt names the app in use.
        assertTrue(opensOnApproval("calculator", "clock", true, allowed))
        assertFalse(opensOnApproval("calculator", "clock", false, allowed))
        assertFalse(opensOnApproval("bank", "clock", true, allowed))
        assertFalse(opensOnApproval("calculator", null, true, allowed))
    }

    @Test fun explicitOpenRetiresPreviousReaderAndNeverRunsOnRenewal() {
        val read = PrivateWindow("org.example.reader", false, scroll = true) { now }
        val old = "Bearer " + read.approve(repeatRead = true)
        val revision = read.revision()
        var launches = 0
        val ticket = read.prepareOpen(revision) {
            launches++
            assertFalse(read.authorize(old))
            assertFalse(read.beginRead(old))
            assertNull(read.current())
        }!!
        assertNull(read.prepareOpen(revision) { fail("stale approval") })
        val key = "Bearer " + read.approve(ticket, repeatRead = true)
        assertTrue(read.authorize(key))
        now = 600001
        assertTrue(read.beginRead(key))
        assertEquals(1, launches)
        assertFalse(read.authorize(old))
    }

    @Test fun failedLaunchRevocationAndExpiryDoNotGrantAccess() {
        val read = PrivateWindow("org.example.reader", false) { now }
        assertNull(window.prepareOpen(window.revision()) { fail("control") })
        assertNull(read.prepareOpen(read.revision()) { error("launch denied") })
        assertNull(read.current())
        assertNull(read.prepareOpen(read.revision()) { read.revoke() })
        val ticket = read.prepareOpen(read.revision()) {}!!
        read.revoke()
        assertNull(read.approve(ticket))
        assertNull(read.prepareOpen(read.revision()) { now = 1800000L })
        assertNull(read.current())
    }

    @Test fun renewableReadIsExplicitScopedAndBounded() {
        assertNull(window.approve(repeatRead=true))
        val read = PrivateWindow("test.app",false) { now }
        val key = "Bearer "+read.approve(repeatRead=true)
        val first = read.current()
        now = 600000
        assertFalse(read.authorize(key))
        assertFalse(read.beginRead("Bearer bogus"))
        assertTrue(read.beginRead(key))
        assertNotEquals(first,read.current())
        assertTrue(read.authorize(key))
        now = 1799999
        assertTrue(read.beginRead(key))
        assertEquals(1L,read.remainingMs())
        now++
        assertFalse(read.beginRead(key))
        assertFalse(read.authorize(key))
        val other = PrivateWindow("test.app",false) { now }
        val old = "Bearer "+other.approve(repeatRead=true)
        other.revoke()
        assertFalse(other.beginRead(old))
    }

    @Test fun longStandbyRequiresSeparateConsentAndCannotExtendControl() {
        assertThrows(IllegalArgumentException::class.java) { PrivateWindow("test.app",true,minutes=120) { now } }
        assertThrows(IllegalArgumentException::class.java) { PrivateWindow("test.app",false,minutes=121) { now } }
        val read = PrivateWindow("test.app",false,minutes=120,scroll=true) { now }
        val standard = "Bearer "+read.approve()
        now = 600000
        assertFalse(read.beginRead(standard))
        val key = "Bearer "+read.approve(repeatRead=true)
        now = 3600001
        assertTrue(read.beginRead(key))
        assertFalse(read.authorize(standard))
        assertEquals(3599999L,read.standbyMs())
        now = 7200000
        assertFalse(read.beginRead(key))
        assertEquals(0L,read.standbyMs())
    }

    @Test fun launchOnlyDoesNotRenewReadOrAutoOpenAtPairing() {
        val launch = PrivateWindow("launch", false, minutes = 10, launchOnly = true) { now }
        assertNull(launch.approve(repeatRead = true))
        assertNull(launch.prepareOpen(launch.revision()) { fail("automatic open") })
        val key = "Bearer " + launch.approve()
        assertTrue(launch.authorize(key))
        assertFalse(launch.beginRead(key))
        now = 600000
        assertFalse(launch.authorize(key))
        assertFalse(launch.open())
    }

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
