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

    @Test fun aKeyboardThatAppearsMovesOrHidesStopsAGesture() {
        // Tree and pixels are the same every time: nothing under the keyboard has to change.
        val free = Box(0, 560, 600, 1145)
        val beside = geometry.copy(area = free, crop = free, jpegWidth = 600, jpegHeight = 585,
            keyboard = Box(700, 300, 1300, 700))
        val ac = guardBox(259, 621, 259, 621)
        fun stops(before: Geometry, now: Geometry) {
            for (check in listOf<(FrameState, FrameState) -> Unit>(
                { a, b -> a.compare(b, afterReview = false, guard = ac) },
                { a, b -> a.compare(b, afterReview = true, guard = ac) },
                { a, b -> a.compareContinuation(b, ac) }))
                assertEquals("frame_geometry_changed", assertThrows(Refused::class.java) {
                    check(state(shape = before), state(shape = now))
                }.code)
        }
        // Dragged, resized, hidden, shown again; none of these places touches the image.
        stops(beside, beside.copy(keyboard = Box(900, 300, 1500, 700)))
        stops(beside, beside.copy(keyboard = Box(700, 300, 1300, 800)))
        stops(beside, beside.copy(keyboard = null))
        stops(beside.copy(keyboard = null), beside)
        // From a frame of the whole window to the region left beside the keyboard, and back.
        val whole = geometry.copy(crop = free, jpegWidth = 600, jpegHeight = 585)
        stops(whole, beside)
        stops(beside, whole)
        state(shape = beside).compareContinuation(state(shape = beside.copy()), ac)
        // A preview allowed for one place is not used for another.
        val grant = PreviewGrant { 0 }
        val small = whole.copy(crop = Box(0, 560, 400, 800), jpegWidth = 400, jpegHeight = 240)
        grant.allow(this, state(shape = small)) { true }
        assertFalse(grant.consume(this, state(shape = small.copy(keyboard = Box(700, 300, 1300, 700)))))
    }

    @Test fun noFrameOrGestureCanReachTheKeyboard() {
        val keys = Box(700, 300, 1300, 700)
        fun shape(crop: Box) = Geometry(1920, 1200, 1, area, crop, crop.r - crop.l, crop.b - crop.t, keys)
        for (crop in listOf(area, Box(0, 42, 701, 1200), Box(800, 400, 900, 500)))
            assertEquals("unsafe_region", assertThrows(Refused::class.java) { shape(crop) }.code)
        // Right beside it: the last accepted pixel still keeps 16px away.
        val left = shape(Box(0, 42, 700, 1200))
        fun at(x: Int) = left.stroke(kotlinx.serialization.json.Json.parseToJsonElement("""{"x":$x,"y":400}""")
            as kotlinx.serialization.json.JsonObject, false)
        assertEquals(683, at(683).x1)
        for (x in listOf(684, 699, 700, 1000)) assertThrows(Refused::class.java) { at(x) }
    }

    @Test fun fingerprintsSeparateContent() {
        assertEquals(fingerprint("AC"), fingerprint("AC"))
        assertNotEquals(fingerprint("AC"), fingerprint("C"))
        assertNotEquals(fingerprint("a\u0000b"), fingerprint("ab"))
    }
}
