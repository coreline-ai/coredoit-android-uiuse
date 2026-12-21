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
    private val port = object : ScreenPort {
        override fun read() = frame
        override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
            beforeDispatch()
            if (!allowed()) return Outcome("not_sent", "cancelled")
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
        val click = command()
        frame = frame.copy(revision = 2L)
        assertEquals("stale_snapshot", engine.execute(click).errorCode)
        frame = frame.copy(nodes = listOf(node, node))
        assertEquals("invalid_node", engine.execute(command()).errorCode)
        frame = frame.copy(packageName = "other")
        assertEquals("blocked_app", assertThrows(Refused::class.java) { engine.screen() }.code)
        assertEquals(0, submitted)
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
        frame = frame.copy(revision = 2L)
        assertEquals("stale_snapshot", engine.execute(swipe).errorCode)
        beforeDispatch = { error("callback lost") }
        val interrupted = command("swipe", "down")
        assertEquals("unknown", engine.execute(interrupted).outcome)
        assertEquals("stale_snapshot", engine.execute(interrupted).errorCode)
        assertEquals(1, submitted)
    }
}
