package com.coredoit.coredoit_android_use.access

import org.junit.Assert.*
import org.junit.Test

class EdgeMaskTest {
    @Test fun limitsHandleToASmallDockedRegion() {
        assertTrue(isSideHandle(1080, 2340, 47, 365, true))
        assertFalse(isSideHandle(1080, 2340, 47, 365, false))
        assertFalse(isSideHandle(1080, 2340, 55, 365, true))
        assertFalse(isSideHandle(1080, 2340, 47, 586, true))
    }
}
