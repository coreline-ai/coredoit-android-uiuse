package com.coredoit.coredoit_android_use.engine

import com.coredoit.coredoit_android_use.engine.contract.*
import org.junit.Assert.*
import org.junit.Test

class ControlEngineTest {
    private var readable = true
    private var writable = true
    private val node = Node("1", "바다", "", listOf("click", "type", "scroll"), "10", "input")
    private var frame = Screen("com.coredoit.fixture", 2, 1L, listOf(node), false)
    private var submitted = 0
    private var duringWait: () -> Unit = { readable = false }
    private var beforeDispatch: () -> Unit = {}
    private var refusal: String? = null
    private val port = object : ScreenPort {
        override fun read() = frame
        override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
            beforeDispatch()
            if (!allowed()) return Outcome("not_sent", "cancelled")
            refusal?.let { return Outcome("not_sent", it) }
            submitted++
            return Outcome("sent")
        }
        override fun awaitChange(revision: Long, timeoutMs: Long) {
            assertTrue(timeoutMs in 1L..100L)
            duringWait()
        }
    }
    private val engine = ControlEngine(port, { readable }, { writable }, "com.coredoit.fixture", "Coredoit Fixture")
    private fun command(action: String = "click", value: String = "") =
        Command(action, engine.screen().snapshotId, "1", value)

    @Test fun comparisonUsesOnlyCompleteScreenReadsAndDoesNotRenewConsumedIds() {
        val first = engine.screen()
        assertNull(first.treeChanged)
        engine.consumeForCapture(first.snapshotId)
        frame = frame.copy(revision = 42)
        val next = engine.screen()
        assertEquals(first.snapshotId, next.previousScreenId)
        assertEquals(false, next.treeChanged)
        engine.find("other")
        frame = frame.copy(nodes = listOf(node.copy(text = "updated")))
        val changed = engine.screen()
        assertEquals(next.snapshotId, changed.previousScreenId)
        assertEquals(true, changed.treeChanged)
        assertEquals("stale_snapshot", engine.execute(Command("click", first.snapshotId, "1", "")).errorCode)
        frame = frame.copy(truncated = true)
        assertNull(engine.screen().treeChanged)
        frame = frame.copy(truncated = false)
        assertNull(engine.screen().previousScreenId)
    }

    @Test fun changedChecksFollowTheSameControlOnly() {
        fun box(id: String, state: String?, resource: String = "r", hidden: Boolean = false) =
            Node(id, "", "", emptyList(), "0 0 1 1", resource, obscured = hidden, checked = state)
        val before = listOf(box("a","off"), box("b","on"), box("c","off"), box("d","off"), box("e",null), box("f","off"))
        val now = listOf(box("a","on"), box("b","on"), box("c","on",resource = "other"), box("d","on",hidden = true),
            box("e","on"), box("f",null), box("new","on"))
        assertEquals(listOf("a"), changedChecks(before, now).map { it.id })
        frame = frame.copy(nodes = listOf(node.copy(checked = "off")))
        engine.screen()
        frame = frame.copy(nodes = listOf(node.copy(checked = "on")))
        assertEquals(true, engine.screen().treeChanged)
    }

    @Test fun onlyFreshReferencesWork() {
        val stale = command()
        val fresh = command()
        assertEquals("stale_snapshot", engine.execute(stale).errorCode)
        assertEquals("sent", engine.execute(fresh).outcome)
        assertEquals("stale_snapshot", engine.execute(fresh).errorCode)
        val next = ControlEngine(port, { true }, { true }, "com.coredoit.fixture", "Coredoit Fixture")
        next.screen()
        assertEquals("stale_snapshot", next.execute(command()).errorCode)
        assertEquals(1, submitted)
    }

    @Test fun nestedSubmissionRejectedWithoutBlocking() {
        val click = command()
        beforeDispatch = { assertEquals("busy", engine.execute(click).errorCode) }
        assertEquals("sent", engine.execute(click).outcome)
        assertEquals(1, submitted)
    }

    @Test fun staleAndAmbiguousTargetsRejected() {
        for (changed in listOf(node.copy(text = "b"), node.copy(description = "b"), node.copy(bounds = "0 0 2 2"),
            node.copy(resource = "b"), node.copy(actions = listOf("click")), node.copy(checked = "on"),
            node.copy(obscured = true), node.copy(clipped = true), node.copy(id = "2"))) {
            frame = frame.copy(nodes = listOf(node))
            val click = command()
            frame = frame.copy(nodes = listOf(changed))
            assertEquals("stale_snapshot", engine.execute(click).errorCode)
        }
        frame = frame.copy(nodes = listOf(node))
        val moved = command()
        frame = frame.copy(windowId = frame.windowId + 1)
        assertEquals("stale_snapshot", engine.execute(moved).errorCode)
        frame = frame.copy(nodes = listOf(node, node))
        assertEquals("invalid_node", engine.execute(command()).errorCode)
        frame = frame.copy(packageName = "other")
        assertEquals("blocked_app", assertThrows(Refused::class.java) { engine.screen() }.code)
        assertEquals(0, submitted)
    }

    @Test fun anEventThatChangedNothingDoesNotRefuseTheAction() {
        val click = command()
        frame = frame.copy(revision = 2L)
        assertEquals("sent", engine.execute(click).outcome)
        // The id is spent like any other: the same request never runs twice.
        assertEquals("stale_snapshot", engine.execute(click).errorCode)
        assertEquals(1, submitted)
        // A screen too long to read whole cannot prove that it is the same.
        frame = frame.copy(truncated = true)
        val partial = command()
        frame = frame.copy(revision = 3L)
        assertEquals("stale_snapshot", engine.execute(partial).errorCode)
        assertEquals(1, submitted)
    }

    @Test fun anEventRightBeforeDispatchIsAskedAgainOnlyForTheSameScreen() {
        var refusals = 1
        var asked = 0
        var onRefusal: () -> Unit = {}
        val busy = object : ScreenPort {
            override fun read() = frame
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
                asked++
                if (refusals-- > 0) {
                    frame = frame.copy(revision = frame.revision + 1)
                    onRefusal()
                    return Outcome("not_sent", "stale_snapshot")
                }
                assertEquals(frame, expected)
                submitted++
                return Outcome("sent")
            }
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val events = ControlEngine(busy, { true }, { true }, "com.coredoit.fixture")
        fun run(action: String = "click", value: String = "") =
            events.execute(Command(action, events.screen().snapshotId, "1", value))
        assertEquals("sent", run().outcome)
        assertEquals(2, asked)
        assertEquals(1, submitted)
        // Never for text: entering it is more than one step.
        refusals = 1; asked = 0
        assertEquals("stale_snapshot", run("type", "a").errorCode)
        assertEquals(1, asked)
        // It gives up when the events do not stop, and at once when something did change.
        refusals = 9; asked = 0
        assertEquals("stale_snapshot", run().errorCode)
        assertEquals(3, asked)
        refusals = 1; asked = 0
        onRefusal = { frame = frame.copy(nodes = listOf(node.copy(text = "b"))) }
        assertEquals("stale_snapshot", run().errorCode)
        assertEquals(1, asked)
        assertEquals(1, submitted)
    }

    @Test fun delayedEditorReadbackDoesNotRepeatWrite() {
        duringWait = { frame = frame.copy(nodes = listOf(node.copy(text = "new"))) }
        assertEquals("matched", engine.execute(command("type", "new")).display)
        assertEquals(1, submitted)
        duringWait = { readable = false }
        assertEquals("unavailable", engine.execute(command("type", "pending")).display)
        assertEquals(2, submitted)
    }

    @Test fun editReadbackIsNotPersistenceAndNeverReplays() {
        duringWait = {}
        assertEquals("matched", engine.execute(command("type", "바다")).display)
        assertEquals("different", engine.execute(command("type", "서울")).display)
        assertEquals("unavailable", engine.execute(command("type", "A".repeat(256))).display)
        beforeDispatch = { frame = frame.copy(windowId = 9) }
        val sent = engine.execute(command("type", "바다"))
        assertEquals("sent", sent.outcome)
        assertEquals("unavailable", sent.display)
        assertEquals(4, submitted)
    }

    @Test fun typeAndScroll() {
        assertEquals("sent", engine.execute(command("type", "바다")).outcome)
        assertEquals("sent", engine.execute(command("scroll", "forward")).outcome)
        assertEquals("invalid_action", engine.execute(command("scroll", "sideways")).errorCode)
        assertEquals(2, submitted)
    }

    @Test fun revokedAtDispatchAndReadOnly() {
        beforeDispatch = { writable = false }
        assertEquals("cancelled", engine.execute(command()).errorCode)
        assertEquals("read_only", engine.execute(command()).errorCode)
        assertEquals(0, submitted)
    }

    @Test fun unknownNeverReplays() {
        val click = command()
        beforeDispatch = { error("timeout") }
        assertEquals("unknown", engine.execute(click).outcome)
        assertEquals("stale_snapshot", engine.execute(click).errorCode)
    }

    @Test fun waitsForExactMatchAndCancels() {
        assertEquals(1L, engine.waitFor("바다").screen.revision)
        assertEquals("cancelled", assertThrows(Refused::class.java) { engine.waitFor("바") }.code)
        readable = true
        duringWait = { frame = frame.copy(revision = 2L, nodes = listOf(node.copy(text = "서울"))) }
        assertEquals(2L, engine.waitFor("서울").screen.revision)
    }

    @Test fun waitMatchesDescriptionLikeFind() {
        frame = frame.copy(nodes = listOf(node.copy(text = "", description = "등호")))
        assertEquals(1, engine.find("등호").screen.nodes.size)
        assertEquals("등호", engine.waitFor("등호").screen.nodes.single().description)
        assertEquals("cancelled", assertThrows(Refused::class.java) { engine.waitFor("등") }.code)
    }

    @Test fun waitBounds() {
        for (timeout in listOf(-1L, 0L, 10_001L)) {
            assertEquals("invalid_arguments", assertThrows(Refused::class.java) {
                engine.waitFor("x", timeout)
            }.code)
        }
        duringWait = { Thread.sleep(3L) }
        assertEquals("timeout", assertThrows(Refused::class.java) { engine.waitFor("x", 2) }.code)
    }

    @Test fun findReturnsExactMatchesAndRejectsUnpublishedIds() {
        frame = frame.copy(nodes = listOf(node, node.copy(id = "2", text = "", description = "바다"),
            node.copy(id = "3", text = "바다 연구소")))
        val hits = engine.find("바다")
        assertEquals(listOf("1", "2"), hits.screen.nodes.map { it.id })
        assertEquals("invalid_node", engine.execute(Command("click", hits.snapshotId, "3")).errorCode)
        assertTrue(engine.find("바").screen.nodes.isEmpty())
        assertEquals("sent", engine.execute(Command("click", engine.find("바다").snapshotId, "2")).outcome)
    }

    @Test fun findNamesTheClickableItemAroundAMatchAndTheListsWhenNothingMatches() {
        fun part(id: String, text: String, vararg actions: String, obscured: Boolean = false) =
            Node(id, text, "", actions.toList(), "0 0 10 10", "", obscured = obscured)
        frame = frame.copy(nodes = listOf(part("0", "", "scroll"), part("0.1", "", "click"), part("0.1.0", ""),
            part("0.1.0.0", "알림"), part("0.2", "", "click"), part("0.2.0", "", "click"), part("0.2.0.0", "일반"),
            part("0.3", "정보"), part("0.10", "", "click"), part("1", "", "scroll", obscured = true)))
        val hit = engine.find("알림")
        assertEquals(listOf("0.1.0.0"), hit.screen.nodes.map { it.id })
        assertEquals("0.1", hit.controls.getValue("0.1.0.0").id)
        assertTrue(hit.lists.isEmpty())
        // Only what the answer named may be used: the list and other rows still need a full read.
        assertEquals("invalid_node", engine.execute(Command("click", hit.snapshotId, "0.2")).errorCode)
        assertEquals("sent", engine.execute(Command("click", hit.snapshotId, "0.1")).outcome)
        // The closest ancestor wins, and a row that only shares a prefix or a list is no control.
        assertEquals("0.2.0", engine.find("일반").controls.getValue("0.2.0.0").id)
        assertTrue(engine.find("정보").controls.isEmpty())
        val none = engine.find("없는 글자")
        assertTrue(none.screen.nodes.isEmpty())
        assertEquals(listOf("0"), none.lists.map { it.id })
        assertEquals("sent", engine.execute(Command("scroll", none.snapshotId, "0", "forward")).outcome)
        assertEquals(2, submitted)
    }

    @Test fun aRequestThatWasNeverSentDoesNotUseUpTheSnapshot() {
        val id = engine.screen().snapshotId
        assertEquals("invalid_node", engine.execute(Command("click", id, "9")).errorCode)
        assertEquals("invalid_action", engine.execute(Command("scroll", id, "1", "sideways")).errorCode)
        // The device port returns its refusals, other ports may throw them.
        refusal = "unsupported_action"
        assertEquals("unsupported_action", engine.execute(Command("scroll", id, "1", "forward")).errorCode)
        refusal = null
        beforeDispatch = { throw Refused("unsupported_action") }
        assertEquals("unsupported_action", engine.execute(Command("scroll", id, "1", "forward")).errorCode)
        beforeDispatch = {}
        assertEquals("sent", engine.execute(Command("click", id, "1")).outcome)
        assertEquals("stale_snapshot", engine.execute(Command("click", id, "1")).errorCode)
        assertEquals(1, submitted)
        // A kept snapshot is still compared with the whole screen, and other refusals still end it.
        val moved = engine.screen().snapshotId
        assertEquals("invalid_node", engine.execute(Command("click", moved, "9")).errorCode)
        frame = frame.copy(nodes = listOf(node.copy(text = "서울")))
        assertEquals("stale_snapshot", engine.execute(Command("click", moved, "1")).errorCode)
        val cancelled = engine.screen().snapshotId
        refusal = "stale_snapshot"
        assertEquals("stale_snapshot", engine.execute(Command("click", cancelled, "1")).errorCode)
        refusal = null
        assertEquals("stale_snapshot", engine.execute(Command("click", cancelled, "1")).errorCode)
        assertEquals(1, submitted)
    }

    @Test fun customTargetAndGlobalActionsAreScoped() {
        val calls = mutableListOf<String>()
        val commands = object : AppCommands {
            override fun open() = Outcome("sent").also { calls.add("open") }
            override fun home() = Outcome("sent").also { calls.add("home") }
            override fun back() = Outcome("sent").also { calls.add("back") }
        }
        val scoped = ControlEngine(port, { readable }, { writable }, "example.app", "Example", commands)
        assertEquals("blocked_app", assertThrows(Refused::class.java) { scoped.screen() }.code)
        assertEquals("blocked_app", scoped.openApp("example.app.other").errorCode)
        assertEquals("sent", scoped.openApp("example.app").outcome)
        frame = frame.copy(packageName = "example.app")
        val id = scoped.screen().snapshotId
        frame = frame.copy(nodes = listOf(node.copy(text = "changed")))
        assertEquals("stale_snapshot", scoped.navigate(id, home = true).errorCode)
        val next = scoped.screen().snapshotId
        writable = false
        assertEquals("read_only", scoped.navigate(next, home = false).errorCode)
        writable = true
        frame = frame.copy(packageName = "other")
        assertEquals("blocked_app", scoped.navigate(next, home = false).errorCode)
        readable = false
        assertEquals("cancelled", assertThrows(Refused::class.java) { scoped.status() }.code)
        assertEquals(listOf("open"), calls)
    }

    @Test fun fullControlLeaseNeedsNoBrowseConsent() {
        val lease = engine.actionLease()
        assertTrue(lease())
        writable = false
        assertFalse(lease())
        assertEquals("read_only", assertThrows(Refused::class.java) { engine.actionLease() }.code)
    }

    @Test fun launchWaitsOutTransitionWindowsWithoutResending() {
        var failures = 2
        val launches = mutableListOf<String>()
        val transitioning = object : ScreenPort {
            override fun read(): Screen {
                if (failures-- > 0) throw Refused("obscured_window")
                return frame
            }
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean) = Outcome("sent")
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val commands = object : AppCommands {
            override fun open() = Outcome("sent").also { launches.add("open") }
            override fun home() = Outcome("sent")
            override fun back() = Outcome("sent")
        }
        val scoped = ControlEngine(transitioning, { true }, { true }, "com.coredoit.fixture", "Fixture", commands)
        assertEquals("sent", scoped.openApp("com.coredoit.fixture").outcome)
        assertTrue(failures < 0)
        assertEquals(listOf("open"), launches)
        assertEquals("com.coredoit.fixture", scoped.screen().screen.packageName)
        val unsafe = object : ScreenPort by transitioning {
            override fun read(): Screen = throw Refused("unsafe_region")
        }
        assertFalse(ControlEngine(unsafe, { true }, { true }, "com.coredoit.fixture").settle(50))
        readable = false
        assertFalse(engine.settle(50))
    }

    @Test fun tornReadsAreReadAgainWithinABoundAndNeverRenewAReference() {
        var torn = 0
        var revision = 1L
        val walk = object : ScreenPort {
            override fun read(): Screen {
                if (torn > 0) { torn--; throw Refused("stale_snapshot") }
                return frame.copy(revision = revision)
            }
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
                submitted++
                return Outcome("sent")
            }
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val reader = ControlEngine(walk, { true }, { true }, "com.coredoit.fixture")
        torn = 3
        val first = reader.screen()
        assertEquals(0, torn)
        // The screen changed while it was read: the new read is consistent, the old reference stale.
        revision++
        frame = frame.copy(nodes = listOf(node.copy(text = "b")))
        torn = 2
        assertEquals("stale_snapshot", reader.execute(Command("click", first.snapshotId, "1", "")).errorCode)
        assertEquals(0, submitted)
        // A screen that never settles still reports stale_snapshot after the bound.
        torn = 4
        assertEquals("stale_snapshot", assertThrows(Refused::class.java) { reader.screen() }.code)
        assertEquals(0, torn)
    }

    @Test fun longClickAndSwipeRequireFreshSupportedNodes() {
        assertEquals("invalid_action", engine.execute(command("long_click")).errorCode)
        frame = frame.copy(nodes = listOf(node.copy(actions = listOf("long_click", "swipe"))))
        assertEquals("sent", engine.execute(command("long_click")).outcome)
        assertEquals("invalid_action", engine.execute(command("swipe", "diagonal")).errorCode)
        val swipe = command("swipe", "left")
        frame = frame.copy(nodes = listOf(frame.nodes[0].copy(text = "b")))
        assertEquals("stale_snapshot", engine.execute(swipe).errorCode)
        beforeDispatch = { error("callback lost") }
        val interrupted = command("swipe", "down")
        assertEquals("unknown", engine.execute(interrupted).outcome)
        assertEquals("stale_snapshot", engine.execute(interrupted).errorCode)
        assertEquals(1, submitted)
    }
}
