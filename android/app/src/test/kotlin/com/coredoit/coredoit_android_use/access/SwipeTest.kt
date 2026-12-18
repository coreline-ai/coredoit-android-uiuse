package com.coredoit.coredoit_android_use.access

import com.coredoit.coredoit_android_use.engine.contract.Refused
import org.junit.Assert.*
import org.junit.Test

class SwipeTest {
    @Test fun pathIsBoundedAndDirectional() {
        assertEquals(Stroke(500, 680, 500, 320), swipeStroke(500, 500, 1000, 1000, "up"))
        assertEquals(Stroke(100, 50, 100, 150), swipeStroke(100, 100, 200, 200, "down"))
        assertEquals(Stroke(150, 100, 50, 100), swipeStroke(100, 100, 200, 200, "left"))
        assertEquals(Stroke(50, 100, 150, 100), swipeStroke(100, 100, 200, 200, "right"))
        assertThrows(Refused::class.java) { swipeStroke(64, 64, 127, 128, "up") }
        assertThrows(Refused::class.java) { swipeStroke(64, 64, 128, 128, "diagonal") }
    }
}
