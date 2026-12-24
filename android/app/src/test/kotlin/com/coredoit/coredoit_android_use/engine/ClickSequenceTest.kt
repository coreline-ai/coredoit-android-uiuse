package com.coredoit.coredoit_android_use.engine

import com.coredoit.coredoit_android_use.engine.contract.*
import org.junit.Assert.*
import org.junit.Test

/** Several clicks in one request: the caller does not look in between, so the engine has to notice for it. */
class ClickSequenceTest {
    private val target = "com.coredoit.fixture"
    private fun key(id: String, name: String, at: Int, resource: String = "key", checked: String? = null) =
        Node(id, name, "", listOf("click"), "$at 0 ${at + 10} 10", resource, checked = checked)
    private fun shown(text: String) = Node("show", text, "", emptyList(), "0 20 90 30", "display")
    private val keys = listOf(key("a", "1", 0), key("b", "2", 10), key("c", "3", 20))
    private var screen = Screen(target, 1, 1, keys + shown(""), false)
    private var control = true
    private var live = true
    private val pressed = mutableListOf<String>()
    /** What the app does with a click. The default writes the key on the display. */
    private var app: (Node) -> Outcome = { type(it); Outcome("sent") }
    private var beforeRead: () -> Unit = {}
    private fun show(nodes: List<Node>, window: Int = screen.windowId) { screen = Screen(target, window, screen.revision + 1, nodes, false) }
    private fun type(key: Node) = show(screen.nodes.map { if (it.id == "show") it.copy(text = it.text + key.text) else it })
    private val port = object : ScreenPort {
        override fun read(): Screen { beforeRead(); return screen }
        override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
            if (!allowed()) return Outcome("not_sent", "cancelled")
            if (expected != screen) return Outcome("not_sent", "stale_snapshot")
            val node = screen.nodes.single { it.id == command.nodeId }
            pressed.add(node.text)
            return app(node)
        }
        override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
    }
    private val engine = ControlEngine(port, { live }, { control }, target)
    private fun run(vararg ids: String, maxMs: Long = 15_000L) = engine.clickSequence(engine.screen().snapshotId, ids.toList(), maxMs)

    @Test fun everyClickIsSentOnceInOrderAndTheAnswerComparesWithWhatTheCallerSaw() {
        val run = run("a", "a", "c", "b", "a")
        assertEquals(listOf("1", "1", "3", "2", "1"), pressed)
        assertEquals(5, run.clicked)
        assertNull(run.stopped)
        val settled = checkNotNull(run.settled)
        assertEquals(listOf("11321"), settled.changedText)
        assertTrue(settled.treeChanged)
        // The id in the answer is the next one to use.
        assertEquals(1, engine.clickSequence(settled.snapshot.snapshotId, listOf("a")).clicked)
        assertEquals(6, pressed.size)
    }

    @Test fun aKeyThatShowsNothingStillCounts() {
        app = { Outcome("sent") }
        val run = run("a", "a")
        assertEquals(2, run.clicked)
        assertEquals(false, run.settled?.treeChanged)
    }

    @Test fun anotherWindowEndsTheRow() {
        app = { if (it.text == "2") show(listOf(key("a", "1", 0), key("b", "2", 10)), window = 2) else type(it); Outcome("sent") }
        val run = run("a", "b", "a", "a")
        assertEquals(listOf("1", "2"), pressed)
        assertEquals(2, run.clicked)
        assertEquals("window_changed", run.stopped)
        assertEquals("sent", run.outcome.outcome)
        assertEquals(true, run.settled?.windowChanged)
    }

    @Test fun aButtonThatMovedChangedOrWentEndsTheRow() {
        val start = screen
        for (after in listOf(
            // A keypad that shuffles its keys after each press.
            listOf(key("a", "3", 0), key("b", "1", 10), key("c", "2", 20)),
            listOf(key("a", "1", 0), key("b", "2", 40), key("c", "3", 20)),
            listOf(key("a", "1", 0), key("b", "삭제", 10), key("c", "3", 20)),
            listOf(key("a", "1", 0), key("b", "2", 10, checked = "on"), key("c", "3", 20)),
            listOf(key("a", "1", 0), key("b", "2", 10).copy(obscured = true, actions = emptyList()), key("c", "3", 20)),
            listOf(key("a", "1", 0), key("c", "3", 20)))) {
            pressed.clear()
            show(start.nodes)
            app = { show(after + shown("x")); Outcome("sent") }
            val run = run("a", "b")
            assertEquals("$after", listOf("1"), pressed)
            assertEquals("button_changed", run.stopped)
            assertEquals(1, run.clicked)
        }
    }

    @Test fun controlsTheCallerDoesNotKnowEndTheRow() {
        app = { show(screen.nodes + key("ok", "결제 확인", 50, "confirm")); Outcome("sent") }
        assertEquals("new_controls", run("a", "a").stopped)
        assertEquals(1, pressed.size)
        // One more of a kind the caller knows is still one it has not seen.
        show(keys + shown(""))
        app = { show(screen.nodes + key("d", "4", 30)); Outcome("sent") }
        assertEquals("new_controls", run("a", "a").stopped)
        // Other list items in the same places are another page.
        show(List(5) { key("k$it", "$it", it * 10) })
        app = { show(screen.nodes.take(1) + List(4) { key("k${it + 1}", "항목 $it", it * 10 + 10) }); Outcome("sent") }
        assertEquals("new_controls", run("k0", "k0").stopped)
        assertEquals(3, pressed.size)
    }

    @Test fun aKeyThatOnlyChangesItsNameDoesNotEndTheRow() {
        show(keys + key("clear", "AC", 40, "clear") + shown(""))
        app = { type(it); show(screen.nodes.map { n -> if (n.id == "clear") n.copy(text = "C") else n }); Outcome("sent") }
        val run = run("a", "b", "c")
        assertNull(run.stopped)
        assertEquals(listOf("1", "2", "3"), pressed)
    }

    /** A node that goes shifts the ids behind it. The button is found by all it shows, never by the old id. */
    @Test fun shiftedIdsStillReachTheSameButton() {
        val hint = Node("0", "입력하세요", "", emptyList(), "0 30 90 40", "hint")
        fun page(vararg names: String) = names.mapIndexed { i, n -> key("${i + 1}", n, (n.first() - '1') * 10) }
        show(listOf(hint) + page("1", "2", "3") + shown(""))
        app = { show(page("1", "2", "3").mapIndexed { i, n -> n.copy(id = "$i") } + shown("x")); Outcome("sent") }
        val run = run("1", "2", "1")
        assertEquals(listOf("1", "2", "1"), pressed)
        assertNull(run.stopped)
        assertEquals(true, run.settled?.nodeIdsMoved)
    }

    @Test fun aClickThatMayHaveBeenSentIsNeverRepeatedAndEndsTheRow() {
        app = { if (pressed.size == 2) Outcome("unknown", "delivery_uncertain") else { type(it); Outcome("sent") } }
        val run = run("a", "b", "c")
        assertEquals(listOf("1", "2"), pressed)
        assertEquals("unknown", run.outcome.outcome)
        assertEquals("delivery_uncertain", run.stopped)
        assertEquals("only the first is known to have arrived", 1, run.clicked)
    }

    @Test fun aRefusedListSendsNothingAndLeavesTheScreenUsable() {
        val id = engine.screen().snapshotId
        for ((ids, code) in listOf(listOf("a", "nowhere") to "invalid_node", listOf("a", "show") to "invalid_action")) {
            val run = engine.clickSequence(id, ids)
            assertEquals(0, run.clicked)
            assertEquals(code, run.outcome.errorCode)
        }
        // Nodes an exact search did not hand out are not the caller's to press.
        assertEquals("invalid_node", engine.clickSequence(engine.find("1").snapshotId, listOf("a", "b")).outcome.errorCode)
        for (ids in listOf(emptyList(), List(SEQUENCE_MAX + 1) { "a" }))
            assertEquals("invalid_arguments", assertThrows(Refused::class.java) { engine.clickSequence(id, ids) }.code)
        control = false
        assertEquals("read_only", assertThrows(Refused::class.java) { engine.clickSequence(id, listOf("a", "b")) }.code)
        assertEquals(emptyList<String>(), pressed)
        control = true
        screen = screen.copy(truncated = true)
        assertEquals("screen_truncated", run("a", "b").outcome.errorCode)
        assertEquals(emptyList<String>(), pressed)
        screen = screen.copy(truncated = false)
        val old = engine.screen().snapshotId
        show(keys.drop(1) + shown(""))
        assertEquals("stale_snapshot", engine.clickSequence(old, listOf("b", "c")).outcome.errorCode)
        assertEquals(emptyList<String>(), pressed)
    }

    /** The display ticks between the look and the click: nothing was sent, so it looks again and sends the click once. */
    @Test fun aScreenThatMovesOnWithoutTouchingTheButtonIsLookedAtAgain() {
        var ticks = 0
        var seen: Screen? = null
        var equal = 0
        beforeRead = {
            // Two reads agree, then the third, which checks the click, sees another second.
            equal = if (seen == screen) equal + 1 else 1
            if (ticks > 0 && equal == 3) { ticks--; equal = 1; show(keys + shown("$ticks")) }
            seen = screen
        }
        app = { type(it); if (pressed.size == 1) ticks = 2; Outcome("sent") }
        var run = run("a", "b", "c")
        assertEquals(listOf("1", "2", "3"), pressed)
        assertNull(run.stopped)
        // One that never holds still is handed back instead.
        pressed.clear()
        app = { type(it); ticks = 99; Outcome("sent") }
        run = run("a", "b", "c")
        assertEquals(listOf("1"), pressed)
        assertEquals(1, run.clicked)
        assertEquals("stale_snapshot", run.stopped)
        assertNotNull(run.settled)
    }

    @Test fun theEndOfTheSessionTheControlOrTheTimeEndsTheRow() {
        app = { type(it); if (pressed.size == 2) live = false; Outcome("sent") }
        var run = run("a", "b", "c")
        assertEquals(listOf("1", "2"), pressed)
        assertEquals(2, run.clicked)
        assertEquals("cancelled", run.stopped)
        assertNull(run.settled)
        live = true
        pressed.clear()
        app = { type(it); control = false; Outcome("sent") }
        run = run("a", "b", "c")
        assertEquals(listOf("1"), pressed)
        assertEquals("read_only", run.stopped)
        control = true
        pressed.clear()
        app = { type(it); Outcome("sent") }
        run = run("a", "b", "c", maxMs = 0)
        assertEquals(listOf("1"), pressed)
        assertEquals("time_limit", run.stopped)
        assertEquals(listOf("1211"), run.settled?.changedText)
    }

    @Test fun anotherAppInFrontEndsTheRow() {
        app = { type(it); beforeRead = { throw Refused("wrong_target") }; Outcome("sent") }
        val run = run("a", "b")
        assertEquals(listOf("1"), pressed)
        assertEquals("wrong_target", run.stopped)
        assertNull(run.settled)
    }
}
