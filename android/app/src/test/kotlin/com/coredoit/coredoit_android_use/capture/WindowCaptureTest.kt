package com.coredoit.coredoit_android_use.capture

import android.accessibilityservice.AccessibilityService
import com.coredoit.coredoit_android_use.engine.contract.Refused
import com.coredoit.coredoit_android_use.text.Box
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeoutException

class WindowCaptureTest {
    @Test fun limitsBothOrientations() {
        assertEquals(512 to 1024, WindowCapture.scaled(1000, 2000))
        assertEquals(1024 to 512, WindowCapture.scaled(2000, 1000))
        assertEquals(300 to 200, WindowCapture.scaled(300, 200))
        assertEquals(1 to 1024, WindowCapture.scaled(1, 3000))
        // K8 full screen below the status bar.
        assertEquals(1024 to 617, WindowCapture.scaled(1920, 1158))
    }

    @Test fun anImageAndroidLostIsAskedForOnceMore() {
        /** [answers] says which request gets an answer. */
        fun ask(vararg answers: Boolean, valid: Boolean = true): Pair<String, Int> {
            var asked = 0
            val reply = CompletableFuture<String>()
            val got = try { WindowCapture.answered(reply, { valid }, 20, 20) { if (answers[asked++]) reply.complete("image $asked") } }
                catch (e: Refused) { "!" + e.code } catch (_: TimeoutException) { "nothing" }
            return got to asked
        }
        assertEquals("image 1" to 1, ask(true))
        assertEquals("image 2" to 2, ask(false, true))
        assertEquals("nothing" to 2, ask(false, false))
        assertEquals("!cancelled" to 1, ask(false, true, valid = false))
        // The first answer was only slow: it is used, not waited for twice.
        val slow = CompletableFuture<String>(); var asked = 0
        assertEquals("first", WindowCapture.answered(slow, { true }, 20, 2_000) { if (++asked == 2) slow.complete("first") })
    }

    @Test fun onlyAnImageAskedForTooSoonIsAskedForAgain() {
        fun ask(vararg answers: Pair<String?, Int>, valid: Boolean = true): Triple<String?, Int, Long> {
            var asked = 0
            var waited = 0L
            val image = try { WindowCapture.spaced({ valid }, { waited += it }) { answers[asked++] } }
                catch (e: Refused) { "!" + e.code }
            return Triple(image, asked, waited)
        }
        val soon = AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
        assertEquals(Triple("image", 1, 0L), ask("image" to 0))
        val (image, asked, waited) = ask(null to soon, "image" to 0)
        assertEquals("image" to 2, image to asked)
        assertTrue(waited > 333)
        // Still too soon: once more is all. Any other error, such as a protected window, is final.
        assertEquals("!capture_failed" to 2, ask(null to soon, null to soon).let { it.first to it.second })
        // Only a protected window is called one; the others say nothing about what is on the screen.
        assertEquals(Triple("!unsafe_capture", 1, 0L), ask(null to AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW))
        for (error in listOf(AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW,
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR))
            assertEquals(Triple("!capture_failed", 1, 0L), ask(null to error))
        // The session ended during the pause: nothing more is asked for.
        assertEquals("!cancelled" to 1, ask(null to soon, "image" to 0, valid = false).let { it.first to it.second })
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

    @Test fun imageEndsAboveADockedKeyboardOnly() {
        // K8: status bar already cropped, keyboard down to the bottom edge.
        assertEquals(640, WindowCapture.aboveKeyboard(0, 42, 1920, 1200, 0, 640, 1920, 1200))
        // Navigation bar cropped first, so the visible part of the keyboard ends there.
        assertEquals(640, WindowCapture.aboveKeyboard(0, 42, 1920, 1152, 0, 640, 1920, 1152))
        // Floating, split or nearly full-screen keyboards are never cropped.
        assertNull(WindowCapture.aboveKeyboard(0, 42, 1920, 1200, 400, 640, 1500, 1200))
        assertNull(WindowCapture.aboveKeyboard(0, 42, 1920, 1200, 0, 500, 1920, 1000))
        assertNull(WindowCapture.aboveKeyboard(0, 42, 1920, 1200, 0, 100, 1920, 1200))
    }

    @Test fun aDockedKeyboardIsCutOffWhateverTheRegion() {
        val area = Box(0, 42, 1920, 1200)
        val above = Box(0, 42, 1920, 640)
        for (region in listOf(null, Box(100, 100, 500, 300), Box(100, 100, 500, 900)))
            assertEquals(above, WindowCapture.besideKeyboard(area, Box(0, 640, 1920, 1200), region))
        // Under a navigation bar that is already cropped, or ending right above it.
        val short = Box(0, 42, 1920, 1152)
        assertEquals(above, WindowCapture.besideKeyboard(short, Box(0, 640, 1920, 1200), null))
        assertEquals(above, WindowCapture.besideKeyboard(short, Box(0, 640, 1920, 1152), null))
        // Nearly the whole screen: no region opens the strip that is left.
        assertNull(WindowCapture.besideKeyboard(area, Box(0, 100, 1920, 1200), null))
        assertNull(WindowCapture.besideKeyboard(area, Box(0, 100, 1920, 1200), Box(0, 42, 1920, 100)))
        assertNull(WindowCapture.besideKeyboard(area, Box(0, 0, 1920, 1200), Box(0, 42, 1920, 100)))
    }

    @Test fun aFloatingKeyboardLeavesOnlyARequestedRegionClearOfIt() {
        val area = Box(0, 42, 1920, 1200)
        val keys = Box(700, 300, 1300, 700)
        // Touching edges is not overlapping; the frame is exactly the region.
        for (region in listOf(Box(0, 42, 1920, 300), Box(0, 700, 1920, 1200), Box(0, 42, 700, 1200), Box(1300, 300, 1920, 700)))
            assertEquals(region, WindowCapture.besideKeyboard(area, keys, region))
        for (region in listOf(null, area, Box(0, 42, 701, 1200), Box(800, 400, 900, 500), Box(0, 42, 1920, 301)))
            assertNull(WindowCapture.besideKeyboard(area, keys, region))
        // Part of the region is a cropped system bar.
        assertNull(WindowCapture.besideKeyboard(area, keys, Box(0, 0, 1920, 300)))
        // Full width but not at the bottom, and a narrow one at the bottom, are floating too.
        for (other in listOf(Box(0, 500, 1920, 1000), Box(400, 640, 1500, 1200))) {
            assertNull(WindowCapture.besideKeyboard(area, other, null))
            assertEquals(Box(0, 42, 1920, 400), WindowCapture.besideKeyboard(area, other, Box(0, 42, 1920, 400)))
        }
        // The same region is refused once the keyboard is dragged onto it.
        val left = Box(0, 42, 600, 1200)
        assertEquals(left, WindowCapture.besideKeyboard(area, keys, left))
        assertNull(WindowCapture.besideKeyboard(area, Box(500, 300, 1100, 700), left))
    }

    @Test fun onlyAnEvenShadowMarginIsCutFromAWindowImage() {
        assertEquals(0, WindowCapture.shadow(1920, 1200, 1920, 1200))
        // A dialog with elevation: 56px on every side.
        assertEquals(56, WindowCapture.shadow(1920 + 112, 758 + 112, 1920, 758))
        // Uneven, odd, smaller or huge differences say nothing about where the window is.
        assertNull(WindowCapture.shadow(1920 + 112, 758, 1920, 758))
        assertNull(WindowCapture.shadow(1920 + 112, 758 + 110, 1920, 758))
        assertNull(WindowCapture.shadow(1921, 759, 1920, 758))
        assertNull(WindowCapture.shadow(1808, 646, 1920, 758))
        assertNull(WindowCapture.shadow(1920 + 600, 758 + 600, 1920, 758))
    }

    @Test fun rejectsPasswordVariantsWithFlags() {
        for (type in listOf(0x81, 0x91, 0xe1, 0x12)) {
            assertTrue(WindowCapture.password(type or 0x20000))
        }
        assertFalse(WindowCapture.password(1))
    }
}
