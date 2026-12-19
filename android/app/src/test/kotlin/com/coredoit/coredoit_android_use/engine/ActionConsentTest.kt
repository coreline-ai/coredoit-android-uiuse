package com.coredoit.coredoit_android_use.engine

import com.coredoit.coredoit_android_use.engine.contract.*
import org.junit.Assert.*
import org.junit.Test

class ActionConsentTest {
    private var now = 0L
    private var token: String? = "first"
    private val gate = ActionConsent({ now }) { token }
    private var calls = 0
    private var screen = Screen("com.coredoit.fixture", 5, 1, listOf(
        Node("a", "확인", "", listOf("click", "type", "scroll"), "12,20", "target")), false)
    private val port = object : ScreenPort {
        override fun read() = screen
        override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
            check(allowed() && expected == screen)
            calls++
            return Outcome("sent")
        }
    }
    private val engine = ControlEngine(port, { true }, { false }, consent = gate)
    private fun request(action: String = "click", value: String = "") =
        engine.execute(Command(action, engine.screen().snapshotId, "a", value))
    private fun approve() = gate.decide(gate.pending()!!.id, true)!!

    @Test fun fixtureSearchCannotProposeOutsideTheSelectedResources() {
        val gate = ActionConsent({ now }, fixtureSearchOnly = true) { token }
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
        val app = ControlEngine(port, { true }, { false }, consent = gate, approvedLaunch = { allowed ->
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
