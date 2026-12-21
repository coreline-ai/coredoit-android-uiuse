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

    private fun state(tiles: List<Long> = List(columns * rows) { it.toLong() }, tree: Byte = 1,
                      full: Byte = 1, target: Byte = 1) =
        FrameState(7, geometry, listOf(tree), listOf(target), listOf(full), listOf(0), tiles, columns)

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
}
