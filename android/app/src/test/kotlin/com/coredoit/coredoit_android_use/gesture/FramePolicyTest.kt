package com.coredoit.coredoit_android_use.gesture

import com.coredoit.coredoit_android_use.engine.contract.Refused
import com.coredoit.coredoit_android_use.text.Box
import org.junit.Assert.*
import org.junit.Test

class FramePolicyTest {
    // K8 calculator: app area below a 42px status bar, keypad crop at the bottom.
    private val area = Box(0, 42, 1920, 1200)
    private val geometry = Geometry(1920, 1200, 1, area, Box(0, 560, 1920, 1145), 1280, 390)
    private val columns = (1920 + TILE - 1) / TILE
    private val rows = (1158 + TILE - 1) / TILE

    // The formula display at the top, the AC key at the bottom left, the keypad container around it.
    private val display = NodePrint(Box(0, 100, 1920, 300), fingerprint("12+7"))
    private val key = NodePrint(Box(200, 580, 320, 660), fingerprint("AC"))
    private val pad = NodePrint(Box(0, 560, 1920, 1145), fingerprint(""))
    private val nodes = listOf(display, pad, key)

    private fun state(tiles: List<Long> = List(columns * rows) { it.toLong() }, tree: Byte = 1,
                      full: Byte = 1, target: Byte = 1, prints: List<NodePrint> = nodes, window: Int = 7,
                      shape: Geometry = geometry) =
        FrameState(window, shape, listOf(tree), listOf(target), listOf(full), listOf(0), tiles, columns, prints)

    private fun touched(screenX: Int, screenY: Int): List<Long> {
        val changed = List(columns * rows) { it.toLong() }.toMutableList()
        val index = ((screenY - area.t) / TILE) * columns + (screenX - area.l) / TILE
        changed[index] = -1
        return changed
    }

    @Test fun blinkingCaretFarFromTheTapNoLongerBlocks() {
        val before = state()
        // The formula caret near the top right blinks; the AC key is at the bottom left.
        val caret = state(touched(1860, 200), full = 2, target = 2)
        val ac = guardBox(259, 621, 259, 621)
        before.compare(caret, afterReview = false, guard = ac)
        before.compare(caret, afterReview = true, guard = ac)
        // Without a guard the old whole-area rules still apply.
        assertEquals("frame_target_changed", assertThrows(Refused::class.java) {
            before.compare(caret, afterReview = false)
        }.code)
    }

    @Test fun anyChangeNearTheGesturePathBlocks() {
        val before = state()
        val ac = guardBox(259, 621, 259, 621)
        assertEquals("frame_target_changed", assertThrows(Refused::class.java) {
            before.compare(state(touched(259 + GUARD - 1, 621)), afterReview = true, guard = ac)
        }.code)
        // A drag guards its whole path, not only the start.
        val drag = guardBox(200, 700, 1500, 900)
        assertEquals("frame_target_changed", assertThrows(Refused::class.java) {
            before.compare(state(touched(1400, 820)), afterReview = false, guard = drag)
        }.code)
    }

    @Test fun structureAndMissingFingerprintsStillBlock() {
        val before = state()
        val ac = guardBox(259, 621, 259, 621)
        assertEquals("frame_tree_changed", assertThrows(Refused::class.java) {
            before.compare(state(tree = 2), afterReview = false, guard = ac)
        }.code)
        assertEquals("frame_target_changed", assertThrows(Refused::class.java) {
            before.compare(state(tiles = emptyList()), afterReview = false, guard = ac)
        }.code)
        assertEquals("frame_target_changed", assertThrows(Refused::class.java) {
            before.compare(state(), afterReview = false, guard = Box(-500, -500, -100, -100))
        }.code)
    }

    @Test fun aReusedFrameIgnoresChangesAwayFromTheTarget() {
        val image = state()
        val ac = guardBox(259, 621, 259, 621)
        // After the previous tap the display shows new text: tree, pixels and node prints changed there.
        val typed = state(touched(900, 200), tree = 2, full = 2, target = 2,
            prints = listOf(display.copy(print = fingerprint("12+7×")), pad, key))
        image.compareContinuation(typed, ac)
        // The first gesture on a frame keeps the full tree rule.
        assertEquals("frame_tree_changed", assertThrows(Refused::class.java) {
            image.compare(typed, afterReview = false, guard = ac)
        }.code)
        // Node order and paths do not matter, only what is where.
        image.compareContinuation(state(prints = listOf(key, display, pad)), ac)
    }

    @Test fun aReusedFrameBlocksChangesAtTheTarget() {
        val image = state()
        val ac = guardBox(259, 621, 259, 621)
        fun code(current: FrameState) = assertThrows(Refused::class.java) { image.compareContinuation(current, ac) }.code
        assertEquals("frame_tree_changed", code(state(prints = listOf(display, pad, key.copy(print = fingerprint("C"))))))
        // A popup over the key is a new node in the guarded area.
        assertEquals("frame_tree_changed", code(state(prints = nodes + NodePrint(Box(150, 560, 700, 900), fingerprint("복사")))))
        assertEquals("frame_target_changed", code(state(touched(259, 621))))
        assertEquals("frame_window_changed", code(state(window = 8)))
        assertEquals("frame_rotated", code(state(shape = geometry.copy(rotation = 0))))
        assertEquals("frame_geometry_changed", code(state(shape = geometry.copy(jpegWidth = 1024))))
        assertEquals("frame_tree_changed", code(state(prints = emptyList())))
        assertEquals("frame_tree_changed", assertThrows(Refused::class.java) {
            state(prints = emptyList()).compareContinuation(state(), ac)
        }.code)
        assertEquals("frame_target_changed", code(state(tiles = emptyList())))
    }

    @Test fun fingerprintsSeparateContent() {
        assertEquals(fingerprint("AC"), fingerprint("AC"))
        assertNotEquals(fingerprint("AC"), fingerprint("C"))
        assertNotEquals(fingerprint("a\u0000b"), fingerprint("ab"))
    }
}
