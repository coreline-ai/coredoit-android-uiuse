package com.coredoit.coredoit_android_use.access

import org.junit.Assert.*
import org.junit.Test

class EdgeMaskTest {
    @Test fun keyboardMustReachTheBottomOrItsNavigationBar() {
        assertTrue(isDockedIme(2000, 1200, 2000, 1128, 1128))
        assertTrue(isDockedIme(2000, 1200, 2000, 1200, null))
        assertFalse(isDockedIme(2000, 1200, 2000, 1127, 1128))
        assertFalse(isDockedIme(2000, 1200, 2000, 1128, null))
        assertFalse(isDockedIme(2000, 1200, 1800, 1128, 1128))
    }

    @Test fun limitsHandleToASmallDockedRegion() {
        assertTrue(isSideHandle(1080, 2340, 47, 365, true))
        assertFalse(isSideHandle(1080, 2340, 47, 365, false))
        assertFalse(isSideHandle(1080, 2340, 55, 365, true))
        assertFalse(isSideHandle(1080, 2340, 47, 586, true))
    }
}
