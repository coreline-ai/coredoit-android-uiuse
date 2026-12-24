package com.coredoit.coredoit_android_use.engine
import com.coredoit.coredoit_android_use.restrictSearch

import com.coredoit.coredoit_android_use.engine.contract.*
import org.junit.Assert.*
import org.junit.Test

class ActionConsentTest {
    private var now = 0L
    private var token: String? = "first"
    private val gate = ActionConsent({ now }) { token }
    private var calls = 0
    /** Runs inside the platform's own check, which then refuses because of an event; null once used up. */
    private var event: (() -> Unit)? = null
    private var screen = Screen("com.coredoit.fixture", 5, 1, listOf(
        Node("a", "확인", "", listOf("click", "type", "scroll"), "12,20", "target")), false)
    private val port = object : ScreenPort {
        override fun read() = screen
        override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
            check(allowed() && expected == screen)
            event?.let { happens -> event = null; happens(); return Outcome("not_sent", "stale_snapshot") }
            calls++
            return Outcome("sent")
        }
    }
    private val engine = ControlEngine(port, { true }, { false }, "com.coredoit.fixture", "Coredoit Fixture", consent = gate)
    private fun request(action: String = "click", value: String = "") =
        engine.execute(Command(action, engine.screen().snapshotId, "a", value))
    private fun approve() = gate.decide(gate.pending()!!.id, true)!!

    @Test fun fixtureSearchCannotProposeOutsideTheSelectedResources() {
        val gate = ActionConsent({ now }, restrict = ::restrictSearch) { token }
        gate.enable(true)
        val pkg = "com.coredoit.fixture"
        val node = screen.nodes.single().copy(resource = "$pkg:id/search_query")
        val command = Command("type", "snap", "a", "부산")
        fun blocked(n: Node, cmd: Command = command, target: String = pkg) {
            assertEquals("outside_fixture_search", assertThrows(Refused::class.java) {
                gate.propose(cmd, n, target, byteArrayOf())
            }.code)
            assertNull(gate.pending())
        }
        blocked(node, target = "com.example.other")
        blocked(node.copy(resource = "$pkg:id/test_password"))
        blocked(node.copy(resource = ""))
        blocked(node, command.copy(value = "a\n부산"))
        blocked(node, command.copy(action = "scroll", value = "forward"))
        blocked(node.copy(resource = "$pkg:id/busan_row"), command.copy(action = "click", value = ""))
        assertThrows(Refused::class.java) { gate.proposeLaunch(pkg) }
        gate.propose(command, node, pkg, byteArrayOf())
        assertTrue(gate.pending()!!.summary.contains("부산"))
        now += 60_000
        assertNull(gate.pending())
        assertEquals("expired", gate.status())
    }

    @Test fun approvalForASwitchIsRefusedWhenItsStateChangedMeanwhile() {
        fun state(value: String) { screen = screen.copy(nodes = screen.nodes.map { it.copy(checked = value) }) }
        gate.enable(true)
        state("off")
        assertEquals("pending_approval", request().outcome)
        val item = approve()
        state("on")
        assertEquals("stale_snapshot", engine.deliver(item).errorCode)
        assertEquals(0, calls)
    }

    @Test fun scopedNavigationNeverAutoApprovesWritingOrUsesAStaleScreen() {
        screen = screen.copy(packageName = "org.example.notes")
        val browse = ControlEngine(port, { true }, { false }, screen.packageName, consent = gate, browse = true)
        fun run(name: String, value: String = "") =
            browse.execute(Command(name, browse.screen().snapshotId, "a", value))
        assertEquals("read_only", run("scroll", "forward").errorCode)
        gate.enable(true)
        assertEquals("sent", run("scroll", "forward").outcome)
        val prior = gate.scrollLease()!!
        val stale = browse.screen().snapshotId
        screen = screen.copy(revision = 3, nodes = screen.nodes.map { it.copy(bounds = "0 5 10 15") })
        assertEquals("stale_snapshot", browse.execute(Command("scroll", stale, "a", "forward")).errorCode)
        assertEquals("pending_approval", run("type", "hello").outcome)
        assertTrue(browse.canBrowse())
        assertEquals("busy", run("scroll", "forward").errorCode)
        gate.decide(gate.pending()!!.id, false)
        assertEquals("pending_approval", run("click").outcome)
        gate.enable(false)
        gate.enable(true)
        assertFalse(prior())
        assertEquals(1, calls)
        screen = screen.copy(truncated = true)
        assertEquals("unsafe_preview", run("scroll", "forward").errorCode)
        token = null
        assertEquals("read_only", run("scroll", "backward").errorCode)
    }

    @Test fun statusIsStableWhileDispatchIsBlockedAndExpiredApprovalReleasesIt() {
        val browse = ControlEngine(port, { true }, { false }, screen.packageName, consent = gate, browse = true)
        gate.enable(true)
        assertEquals("pending_approval", request().outcome)
        val item = approve()
        assertTrue(browse.canBrowse())
        assertNull(gate.scrollLease())
        now += 10_000
        assertEquals("expired", browse.actionStatus())
        assertNotNull(gate.scrollLease())
        assertEquals("cancelled", browse.deliver(item).errorCode)
        token = null
        assertFalse(browse.canBrowse())
        assertEquals(0, calls)
    }

    @Test fun oneApprovalOneDelivery() {
        assertEquals("read_only", request().errorCode)
        gate.enable(true)
        assertEquals("read_only", request("swipe", "up").errorCode)
        assertEquals("pending_approval", request().outcome)
        assertEquals("busy", request().errorCode)
        assertEquals(0, calls)
        val approved = approve()
        assertTrue(runCatching { gate.decide(approved.id, true) }.isFailure)
        screen = screen.copy(revision = 7)
        assertEquals("sent", engine.deliver(approved).outcome)
        assertEquals("cancelled", engine.deliver(approved).errorCode)
        assertEquals(1, calls)
    }

    @Test fun anEventThatChangesNothingDoesNotUseUpAnApproval() {
        gate.enable(true)
        request()
        event = { screen = screen.copy(revision = 8) }
        assertEquals("sent", engine.deliver(approve()).outcome)
        assertEquals(1, calls)
        // A screen that did change needs a new decision, and typing is never handed over twice.
        request()
        event = { screen = screen.copy(revision = 9, nodes = screen.nodes.map { it.copy(text = "다름") }) }
        assertEquals("stale_snapshot", engine.deliver(approve()).errorCode)
        request("type", "값")
        event = { screen = screen.copy(revision = 10) }
        assertEquals("stale_snapshot", engine.deliver(approve()).errorCode)
        assertEquals(1, calls)
    }

    @Test fun approvalBorrowsOnlyTheContainersOwnChildText() {
        gate.enable(true)
        screen = screen.copy(nodes = listOf(
            Node("c", "", "", listOf("click"), "0,0", ""),
            Node("c.0", "설\u200b정", "", emptyList(), "0,0", ""),
            Node("d", "", "", listOf("click"), "0,10", "app:id/row"),
            Node("e", "다른 항목", "", emptyList(), "0,20", "")))
        assertEquals("pending_approval", engine.execute(Command("click", engine.screen().snapshotId, "c", "")).outcome)
        assertTrue(gate.pending()!!.summary.contains("「설정」"))
        gate.decide(gate.pending()!!.id, false)
        // No own words and no children: the resource name is shown, a sibling never is.
        assertEquals("pending_approval", engine.execute(Command("click", engine.screen().snapshotId, "d", "")).outcome)
        assertFalse(gate.pending()!!.summary.contains("다른 항목"))
        gate.decide(gate.pending()!!.id, false)
        screen = screen.copy(nodes = listOf(Node("f", "", "", listOf("click"), "0,0", "")))
        assertEquals("unsafe_preview", engine.execute(Command("click", engine.screen().snapshotId, "f", "")).errorCode)
        assertEquals(0, calls)
    }

    @Test fun textPreviewRevocationAndChanges() {
        gate.enable(true)
        assertEquals("unsafe_preview", request("type", "a\nb").errorCode)
        assertEquals("pending_approval", request("type", "새 값").outcome)
        assertTrue(gate.pending()!!.summary.contains("새 값"))
        val stale = approve()
        screen = screen.copy(windowId = 6)
        assertEquals("stale_snapshot", engine.deliver(stale).errorCode)
        request()
        val revoked = approve()
        token = "rotated"
        assertEquals("cancelled", engine.deliver(revoked).errorCode)
        assertFalse(gate.enabled())
        assertEquals(0, calls)
    }

    @Test fun expiryAndDenial() {
        gate.enable(true)
        request()
        now += 60_000
        assertNull(gate.pending())
        request()
        assertNull(gate.decide(gate.pending()!!.id, false))
        assertNull(gate.pending())
        request()
        val late = approve()
        now += 10_000
        assertEquals("cancelled", engine.deliver(late).errorCode)
        assertEquals(0, calls)
    }

    @Test fun scrollThenLaunchOnlySelectedPackage() {
        val target = "com.coredoit.fixture"
        val app = ControlEngine(port, { true }, { false }, "com.coredoit.fixture", "Coredoit Fixture", consent = gate, approvedLaunch = { allowed ->
            check(allowed())
            calls++
            Outcome("sent")
        })
        assertEquals("read_only", app.openApp(target).errorCode)
        gate.enable(true)
        assertEquals("pending_approval", request("scroll", "forward").outcome)
        assertEquals("pending_approval", engine.actionStatus())
        val scroll = approve()
        assertEquals("sent", engine.deliver(scroll).outcome)
        assertEquals("sent", engine.actionStatus())
        assertEquals("blocked_app", app.openApp("other").errorCode)
        assertEquals("pending_approval", app.openApp(target).outcome)
        assertEquals(1, calls)
        val launch = approve()
        assertEquals("sent", app.deliver(launch).outcome)
        assertEquals("cancelled", app.deliver(launch).errorCode)
        assertEquals(2, calls)
        app.openApp(target)
        val revoked = approve()
        token = null
        assertEquals("cancelled", app.deliver(revoked).errorCode)
        assertNull(app.actionStatus())
        assertEquals(2, calls)
    }
}
