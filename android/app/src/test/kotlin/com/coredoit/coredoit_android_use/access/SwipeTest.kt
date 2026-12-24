package com.coredoit.coredoit_android_use.access

import com.coredoit.coredoit_android_use.engine.contract.Refused
import com.coredoit.coredoit_android_use.text.Box
import org.junit.Assert.*
import org.junit.Test

class SwipeTest {
    @Test fun twoTapsOfOneGestureAreADoubleTapForAndroid() {
        assertEquals(listOf(0L), tapStarts(1, 65))
        val (first, second) = tapStarts(2, 65)
        // ViewConfiguration: at least 40 and at most 300 ms from the first tap's end to the second one's start.
        assertTrue(second - (first + 65) in 40L..300L)
    }

    @Test fun aSwipePassesByWhatItMustNotTouch() {
        val list = Box(0, 63, 1080, 1517)
        val middle = clearStroke(list, "up", emptyList())
        assertEquals(swipeStroke(540, 790, 1080, 1454, "up"), middle)
        // A password field across the middle: lower in the same list, then higher when that is covered too.
        val password = Box(48, 600, 1032, 760)
        val below = clearStroke(list, "up", listOf(password))!!
        assertTrue(list.contains(below.reach()) && !password.overlaps(below.reach()) && below.y1 > below.y2)
        assertEquals(360, below.y1 - below.y2)
        val field = Box(0, 700, 1080, 1517)
        val above = clearStroke(list, "down", listOf(field))!!
        assertTrue(list.contains(above.reach()) && above.reach().b <= 700 && above.y1 < above.y2)
        // No room left: nothing is sent.
        assertNull(clearStroke(list, "up", listOf(Box(0, 300, 1080, 1300))))
        assertNull(clearStroke(list, "left", listOf(list)))
    }

    @Test fun pathIsBoundedAndDirectional() {
        assertEquals(Stroke(500, 680, 500, 320), swipeStroke(500, 500, 1000, 1000, "up"))
        assertEquals(Stroke(100, 50, 100, 150), swipeStroke(100, 100, 200, 200, "down"))
        assertEquals(Stroke(150, 100, 50, 100), swipeStroke(100, 100, 200, 200, "left"))
        assertEquals(Stroke(50, 100, 150, 100), swipeStroke(100, 100, 200, 200, "right"))
        assertThrows(Refused::class.java) { swipeStroke(64, 64, 127, 128, "up") }
        assertThrows(Refused::class.java) { swipeStroke(64, 64, 128, 128, "diagonal") }
    }
}
