package com.coredoit.coredoit_android_use.access

import android.view.accessibility.AccessibilityWindowInfo as Window
import com.coredoit.coredoit_android_use.engine.contract.Refused
import com.coredoit.coredoit_android_use.text.Box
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

    // K8 landscape: a 1920x1200 app on layer 5 under a 42px status bar.
    private val app = Box(0, 0, 1920, 1200)
    private val status = window(Box(0, 0, 1920, 42), Window.TYPE_SYSTEM)
    private fun window(bounds: Box, type: Int = Window.TYPE_INPUT_METHOD, layer: Int = 9, engaged: Boolean = false) =
        OtherWindow(type, layer, engaged, bounds)
    private fun cover(vararg others: OtherWindow) = coverOf(app, 5, others.toList())
    private fun code(vararg others: OtherWindow) =
        assertThrows(Refused::class.java) { cover(*others) }.code

    @Test fun aKeyboardAnywhereIsOneCoveredPlace() {
        assertEquals(Cover(listOf(status.bounds), null), cover(status))
        for (keys in listOf(
            Box(0, 640, 1920, 1200),   // docked
            Box(0, 640, 1920, 1128),   // docked above a navigation bar
            Box(700, 300, 1300, 700),  // floating
            Box(0, 500, 1920, 1000),   // full width, not at the bottom
            Box(0, 60, 1920, 1200),    // nearly the whole screen
            Box(0, 0, 1920, 1200)))    // all of it: nothing below it stays readable
            assertEquals(Cover(listOf(status.bounds, keys), keys), cover(window(keys), status))
        // Dragged partly off the screen: only the part over the app counts.
        assertEquals(Box(1700, 900, 1920, 1200), cover(window(Box(1700, 900, 2300, 1300))).keyboard)
        // Entirely outside, or below the app: covers nothing.
        assertEquals(Cover(emptyList(), null), cover(window(Box(0, 1200, 1920, 1700))))
        assertEquals(Cover(emptyList(), null), cover(window(Box(700, 300, 1300, 700), layer = 4)))
    }

    @Test fun theGapOfASplitKeyboardCountsAsCovered() {
        val left = window(Box(0, 700, 500, 1200))
        val right = window(Box(1420, 700, 1920, 1200))
        val whole = Box(0, 700, 1920, 1200)
        // One window is reported by the box around both halves; two windows are joined the same way.
        assertEquals(Cover(listOf(whole), whole), cover(window(whole)))
        assertEquals(Cover(listOf(whole), whole), cover(left, right))
        assertEquals(cover(left, right), cover(right, left))
    }

    @Test fun aFloatingKeyboardIsApartFromTheNavigationStripItLeavesBelow() {
        // As Gboard reports it on Android 14: one window over most of the screen, two places in it.
        val keys = Box(1265, 413, 1915, 968)
        val strip = Box(0, 1116, 1920, 1200)
        val whole = Box(0, 413, 1920, 1200)
        assertEquals(Cover(listOf(keys, strip), keys), cover(window(whole).copy(parts = listOf(keys, strip))))
        assertEquals(cover(window(whole).copy(parts = listOf(keys, strip))), cover(window(whole).copy(parts = listOf(strip, keys))))
        // Dragged down onto the strip it is still told apart from it.
        val low = Box(1265, 561, 1915, 1116)
        assertEquals(Cover(listOf(low, strip), low), cover(window(whole).copy(parts = listOf(low, strip))))
        // A split one joins its halves, never the strip; the strip alone is all there is of a keyboard.
        val halves = listOf(Box(0, 500, 500, 900), Box(1420, 500, 1920, 900))
        assertEquals(Box(0, 500, 1920, 900), cover(window(whole).copy(parts = halves + strip)).keyboard)
        assertEquals(Cover(listOf(strip), strip), cover(window(strip)))
        // Too tall, too narrow or not at the bottom edge: part of the keyboard, so it widens the box.
        for (other in listOf(Box(0, 1000, 1920, 1200), Box(10, 1116, 1920, 1200), Box(0, 1016, 1920, 1100)))
            assertEquals(keys.around(other), cover(window(whole).copy(parts = listOf(keys, other))).keyboard)
        // Places say what is covered, not whether the window is allowed.
        assertEquals("ambiguous_window", code(window(whole, engaged = true).copy(parts = listOf(keys, strip))))
        assertEquals("obscured_window", code(window(whole, Window.TYPE_SYSTEM).copy(parts = listOf(keys, strip))))
    }

    @Test fun everyStepOfAMovingKeyboardIsADifferentCover() {
        val steps = (0..4).map { cover(window(Box(100 + 200 * it, 300, 700 + 200 * it, 700))) }
        assertEquals(5, steps.toSet().size)
        assertNotEquals(steps.first(), cover())
    }

    @Test fun onlyAnUnfocusedKeyboardMayFloatOverTheApp() {
        val floating = Box(700, 300, 1300, 700)
        assertEquals("ambiguous_window", code(window(floating, engaged = true)))
        assertEquals("ambiguous_window", code(window(Box(0, 640, 1920, 1200), engaged = true)))
        for (type in listOf(Window.TYPE_SYSTEM, Window.TYPE_ACCESSIBILITY_OVERLAY, Window.TYPE_MAGNIFICATION_OVERLAY, -1)) {
            assertEquals("obscured_window", code(window(floating, type)))
            assertEquals("obscured_window", code(window(Box(0, 640, 1920, 1200), type)))
            // A keyboard on screen does not excuse another window.
            assertEquals("obscured_window", code(window(floating), window(Box(800, 400, 900, 500), type)))
        }
        assertEquals("ambiguous_window", code(window(Box(0, 590, 1920, 610), Window.TYPE_SPLIT_SCREEN_DIVIDER)))
        // A keyboard whose size is unknown cannot be masked.
        assertEquals("obscured_window", code(window(Box(700, 300, 700, 700))))
    }

    @Test fun contentEndsAtTheBarsAnAppDrawsUnder() {
        val phone = Box(0, 0, 1080, 2400)
        val top = Box(0, 0, 1080, 63)
        val bottom = Box(0, 2274, 1080, 2400)
        val inside = Box(0, 63, 1080, 2274)
        assertEquals(phone, betweenBars(phone, emptyList()))
        assertEquals(inside, betweenBars(phone, listOf(top, bottom)))
        assertEquals(inside, betweenBars(phone, listOf(bottom, top)))
        // A list over the whole window is no longer covered by either bar; a row under one is cut there.
        assertFalse(listOf(top, bottom).any { it.overlaps(phone.clip(inside)) })
        assertEquals(Box(0, 2200, 1080, 2274), Box(0, 2200, 1080, 2330).clip(inside))
        // Bars at the sides, as in landscape with buttons.
        assertEquals(Box(96, 42, 1920, 1200), betweenBars(app, listOf(Box(0, 0, 96, 1200), Box(0, 0, 1920, 42))))
        assertEquals(Box(0, 0, 1824, 1200), betweenBars(app, listOf(Box(1824, 0, 1920, 1200))))
    }

    @Test fun onlyBarsEndTheContentAnythingElseStillCoversIt() {
        for (other in listOf(
            Box(0, 640, 1920, 1200),    // a docked keyboard
            Box(700, 300, 1300, 700),   // a floating one
            Box(1880, 400, 1920, 600),  // a side handle
            Box(10, 0, 1920, 42),       // not the whole edge
            Box(0, 100, 1920, 142),     // a bar away from the edge
            Box(0, 0, 1920, 200),       // too thick for a bar
            app)) assertEquals(app, betweenBars(app, listOf(other)))
    }

    @Test fun aDockedKeyboardEndsThePageLikeABar() {
        val phone = Box(0, 63, 1080, 2274)
        // Down to the bottom edge, behind the navigation bar, or ending just above it.
        for (bottom in listOf(2400, 2274)) assertEquals(Box(0, 63, 1080, 1500), aboveKeyboard(phone, Box(0, 1500, 1080, bottom)))
        assertEquals(Box(0, 42, 1920, 640), aboveKeyboard(Box(0, 42, 1920, 1200), Box(0, 640, 1920, 1200)))
        // A list that runs on behind it is cut there, not covered, and its middle can be acted on.
        val keys = Box(0, 640, 1920, 1200)
        val list = Box(0, 120, 1920, 1200).clip(aboveKeyboard(app, keys))
        assertEquals(Box(0, 120, 1920, 640), list)
        assertFalse(keys.overlaps(list))
    }

    @Test fun anyOtherKeyboardStillOnlyCovers() {
        val phone = Box(0, 63, 1080, 2274)
        assertEquals(phone, aboveKeyboard(phone, null))
        for (keys in listOf(
            Box(100, 1200, 980, 1900),  // floating
            Box(0, 1200, 1080, 2000),   // whole width, but the page goes on below it
            Box(0, 1500, 700, 2400),    // one-handed, to the side
            Box(0, 0, 1080, 2400),      // nothing of the app is left
            Box(0, 63, 1080, 2400),
            Box(0, 2274, 1080, 2400)))  // only behind the navigation bar
            assertEquals(phone, aboveKeyboard(phone, keys))
    }

    @Test fun edgeBarsAndAHandleAreStillMaskedAsBefore() {
        val navigation = window(Box(0, 1128, 1920, 1200), Window.TYPE_SYSTEM)
        val handle = window(Box(1880, 400, 1920, 600), Window.TYPE_SYSTEM)
        assertEquals(Cover(listOf(status.bounds, navigation.bounds, handle.bounds), null), cover(status, navigation, handle))
        assertEquals("obscured_window", code(window(Box(0, 0, 1920, 200), Window.TYPE_SYSTEM)))
        assertEquals("obscured_window", code(window(handle.bounds, Window.TYPE_ACCESSIBILITY_OVERLAY)))
    }
}
