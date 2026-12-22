package com.coredoit.coredoit_android_use.capture

import org.junit.Assert.*
import org.junit.Test

class WindowCaptureTest {
    @Test fun limitsBothOrientations() {
        assertEquals(512 to 1024, WindowCapture.scaled(1000, 2000))
        assertEquals(1024 to 512, WindowCapture.scaled(2000, 1000))
        assertEquals(300 to 200, WindowCapture.scaled(300, 200))
        assertEquals(1 to 1024, WindowCapture.scaled(1, 3000))
        // K8 full screen below the status bar.
        assertEquals(1024 to 617, WindowCapture.scaled(1920, 1158))
    }

    @Test fun cropsOnlyThinEdgeSystemBars() {
        // K8 Android 14: a 42px status bar over a full-screen 1920x1200 app window.
        assertArrayEquals(intArrayOf(0, 42, 1920, 1200), WindowCapture.edgeCrop(0, 0, 1920, 1200, 0, 0, 1920, 42))
        assertArrayEquals(intArrayOf(0, 0, 1920, 1116), WindowCapture.edgeCrop(0, 0, 1920, 1200, 0, 1116, 1920, 1200))
        assertArrayEquals(intArrayOf(96, 0, 1920, 1200), WindowCapture.edgeCrop(0, 0, 1920, 1200, 0, 0, 96, 1200))
        assertArrayEquals(intArrayOf(0, 0, 1824, 1200), WindowCapture.edgeCrop(0, 0, 1920, 1200, 1824, 0, 1920, 1200))
        // Thick, floating or covering windows are never cropped.
        assertNull(WindowCapture.edgeCrop(0, 0, 1920, 1200, 0, 0, 1920, 200))
        assertNull(WindowCapture.edgeCrop(0, 0, 1920, 1200, 100, 500, 400, 540))
        assertNull(WindowCapture.edgeCrop(0, 0, 1920, 1200, 0, 0, 1920, 1200))
    }

    @Test fun rejectsPasswordVariantsWithFlags() {
        for (type in listOf(0x81, 0x91, 0xe1, 0x12)) {
            assertTrue(WindowCapture.password(type or 0x20000))
        }
        assertFalse(WindowCapture.password(1))
    }
}
