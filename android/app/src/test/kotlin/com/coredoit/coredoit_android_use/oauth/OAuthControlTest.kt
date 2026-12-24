package com.coredoit.coredoit_android_use.oauth

import com.coredoit.coredoit_android_use.engine.ActionConsent
import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.integration.VisualPort
import com.coredoit.coredoit_android_use.mcp.LocalMcpServer
import com.coredoit.coredoit_android_use.mcp.LoopbackClient
import com.coredoit.coredoit_android_use.mcp.testPort
import com.coredoit.coredoit_android_use.session.SessionAccess
import com.coredoit.coredoit_android_use.text.Box
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

private const val READ = "phone:read"
private const val ASK = "phone:read phone:request"
private const val ALL = "phone:read phone:request phone:control"

/** phone:control over loopback, with canned metadata. No service account and no public address is involved. */
class OAuthControlTest {
    private var now = 0L
    private var active = true
    private var switch: Any? = null
    private var oauth = service()

    private fun service(clients: List<StaticClient> = emptyList(), trial: Boolean = false) =
        OAuthService(ISSUER, clients, restrictedClient = trial, restrictedActions = trial, control = { switch }) { active }
            .apply { clock = { now }; metadata = offlineMetadata() }

    private fun recorded() = checkNotNull(javaClass.getResource("/oauth/without-control.txt")).readText()

    /** Authorization up to the code handed to the service, checking what the owner is told on the way. */
    private fun OAuthPeer.consent(scope: String?, controls: Boolean = false): String {
        val pin = oauth.issueCode()
        val page = open(scope)
        assertEquals(controls, page.contains("확인 없이 앱을 조작하는 권한입니다"))
        val waiting = enter(pin)
        assertEquals(controls, waiting.contains("확인 없이 앱을 조작합니다"))
        val pending = requireNotNull(oauth.pending())
        assertEquals(controls, pending.controls)
        assertEquals(controls, pending.name.contains("확인 없이 앱 조작"))
        // A caller that does not know about control cannot approve it by accident.
        assertEquals(!controls, oauth.approve(pending.id))
        if (controls) assertTrue(oauth.approve(pending.id, acceptControl = true))
        return codeIn(poll(302))
    }
    private fun OAuthPeer.token(scope: String?, controls: Boolean = false) = tokenIn(exchange(consent(scope, controls)))
    private fun bearer(token: String) = oauth.authorize("Bearer $token")

    /** The device side as the app wires it: the session allows control, the peer's token has to as well. */
    private inner class Device(private val session: Boolean = true) : ScreenPort {
        val sent = mutableListOf<String>()
        var beforeSend: () -> Unit = {}
        val gate = ActionConsent({ now }) { oauth.takeIf { it.canRequest() }?.accessId() }
        val access = SessionAccess().apply { published = true }
        private fun control() = access.mayControl(session) { oauth.canControl() }
        override fun read() = Screen("org.example.notes", 1, sent.size.toLong(), listOf(
            Node("a", "저장", "", listOf("click", "type"), "0,0,10,10", "save")), false)
        override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
            beforeSend()
            // The platform port reports a refusal as an outcome, never as an exception.
            if (!allowed()) return Outcome("not_sent", "cancelled")
            sent += command.action
            return Outcome("sent")
        }
        var onWait: () -> Unit = {}
        override fun awaitChange(revision: Long, timeoutMs: Long) = onWait()
        val engine = ControlEngine(this, { active }, { active && control() }, "org.example.notes", "메모", consent = gate)
        private fun owner() = oauth.accessId()?.takeIf { control() }
        val server = LocalMcpServer(engine, oauth = { oauth }, peer = { access.owner { oauth.accessId() } }, visuals = {
            owner()?.let { mine -> object : VisualPort {
                private fun check() { if (owner() != mine) throw Refused("cancelled") }
                override fun capture(engine: ControlEngine, id: String, crop: Box?): Pair<JsonObject, ByteArray> {
                    check()
                    engine.consumeForCapture(id)
                    return buildJsonObject { put("frameId", "f") } to byteArrayOf(1, 2, 3)
                }
                override fun act(engine: ControlEngine, key: String, action: String, args: JsonObject,
                after: (ControlEngine.Settled) -> Unit): JsonObject {
                    check()
                    sent += action
                    return buildJsonObject { put("outcome", "sent") }
                }
            } }
        })
    }

    private fun onDevice(device: Device = Device(), test: (Int, Device) -> Unit) {
        val port = testPort()
        device.server.startOn(port) { active && oauth.authorize(it) }
        try { test(port, device) } finally { device.server.stop() }
    }

    private fun mcp(port: Int, token: String) = LoopbackClient(port) { token }.also {
        it.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}""")
        it.rpc("notifications/initialized", "{}", 202)
    }
    private fun LoopbackClient.tools() = rpc("tools/list", "{}").getValue("tools").jsonArray
        .map { it.jsonObject.getValue("name").jsonPrimitive.content }.toSet()
    private fun LoopbackClient.click(): JsonObject =
        call("click", """{"snapshotId":${call("screen")["snapshotId"]},"nodeId":"a"}""")
    private fun JsonObject.text(key: String) = get(key)?.jsonPrimitive?.content

    @Test fun switchOffIsTheRecordedServiceWithoutThePermission() {
        assertEquals(recorded(), transcript { client, actions ->
            OAuthService(ISSUER, emptyList(), restrictedClient = client, restrictedActions = actions) { true }
        })
    }

    @Test fun switchedOffAgainIsAlsoTheRecordedService() = assertEquals(recorded(), transcript { client, actions ->
        var on: Any? = Any()
        OAuthService(ISSUER, emptyList(), restrictedClient = client, restrictedActions = actions, control = { on }) { true }.also {
            it.metadata = offlineMetadata()
            serving({ it }) { port ->
                // Leave an open form and an unapproved request behind, then turn it off.
                val pin = it.issueCode()
                val peer = OAuthPeer(port, CHATGPT)
                if (!client) {
                    peer.open(ALL)
                    peer.enter(pin)
                    assertTrue(requireNotNull(it.pending()).controls)
                }
            }
            on = null
        }
    })

    @Test fun bothServicesGoFromRegistrationToActingWithoutDevicePrompts() {
        switch = Any()
        for ((client, host) in listOf(CHATGPT to "chatgpt.com", CLAUDE to "claude.ai")) onDevice { port, device ->
            val peer = OAuthPeer(port, client)
            // Registration: the service reads the metadata and presents its own pinned document as its name.
            for (path in listOf("oauth-protected-resource/mcp", "oauth-authorization-server"))
                assertTrue(peer.send("/.well-known/$path").contains(""""scopes_supported":["phone:read","phone:request","phone:control"]"""))
            assertTrue(peer.send(peer.authorizeUrl(ALL)).contains("승인 결과를 받는 곳: $host"))
            val response = peer.exchange(peer.consent(ALL, controls = true))
            assertTrue(response.contains(""""scope":"$ALL""""))
            assertFalse(response.contains("refresh_token"))
            val token = tokenIn(response)
            assertTrue(oauth.canControl())
            assertFalse(oauth.canRequest())

            val mcp = mcp(port, token)
            assertTrue(mcp.tools().containsAll(setOf("android_screen", "android_click", "android_frame", "android_gesture")))
            assertEquals("true", mcp.call("status").text("canControl"))
            assertEquals("org.example.notes", mcp.call("screen").text("package"))
            assertEquals("sent", mcp.click().text("outcome"))
            val frame = mcp.rpc("tools/call",
                """{"name":"android_frame","arguments":{"snapshotId":${mcp.call("screen")["snapshotId"]}}}""")
            assertEquals("image", frame.getValue("content").jsonArray[1].jsonObject.text("type"))
            assertEquals("sent", mcp.call("gesture", """{"frameId":"f","kind":"tap","x":1,"y":1}""").text("outcome"))
            assertEquals(listOf("click", "tap"), device.sent)
            assertNull(device.gate.pending())

            // The service signs out: the same token is refused by the next request.
            peer.send("/oauth/revoke", client.substringBefore('&') + "&token=$token")
            mcp.rpc("tools/list", "{}", 401)
        }
    }

    @Test fun anAutonomousSessionGivesLesserPeersOnlyTheirOwnPermission() {
        switch = Any()
        onDevice { port, device ->
            // Not asked for: reading only, even though the session itself could act.
            for (scope in listOf(null, READ)) {
                val mcp = mcp(port, OAuthPeer(port, CLAUDE).token(scope))
                assertEquals("false", mcp.call("status").text("canControl"))
                assertEquals("read_only", mcp.click().text("errorCode"))
                assertEquals("read_only", mcp.call("open_app", """{"package":"org.example.notes"}""").text("errorCode"))
                assertTrue(mcp.tools().none { it in setOf("android_frame", "android_gesture") })
            }
            // Asked for approval per action: nothing is sent before the owner approves that one action.
            val asking = mcp(port, OAuthPeer(port, CHATGPT).token(ASK))
            assertEquals("read_only", asking.click().text("errorCode"))
            device.gate.enable(true)
            assertEquals("pending_approval", asking.click().text("outcome"))
            assertTrue(device.sent.isEmpty())
            assertTrue(asking.tools().none { it in setOf("android_frame", "android_gesture") })
            val item = device.gate.decide(device.gate.pending()!!.id, true)!!
            assertEquals("sent", device.engine.deliver(item).outcome)
            assertEquals(listOf("click"), device.sent)
            // A later peer with control replaces it; the earlier one is gone, not upgraded.
            val token = OAuthPeer(port, CLAUDE).token(ALL, controls = true)
            assertFalse(device.gate.enabled())
            asking.rpc("tools/list", "{}", 401)
            assertEquals("sent", mcp(port, token).click().text("outcome"))
            assertEquals(2, device.sent.size)
        }
    }

    @Test(timeout = 30000) fun callsQueuedByAnEarlierPeerNeverRunOnALaterPeersControl() {
        switch = Any()
        val device = Device()
        val waiting = java.util.concurrent.CountDownLatch(1)
        val approved = java.util.concurrent.CountDownLatch(1)
        onDevice(device) { port, _ ->
            val token = OAuthPeer(port, CHATGPT).token(READ)
            val client = mcp(port, token)
            val snapshot = client.call("screen")["snapshotId"]
            device.onWait = { waiting.countDown(); approved.await() }
            fun tool(id: Int, name: String, args: String) =
                """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"android_$name","arguments":$args}}"""
            var reply = ""
            val batch = kotlin.concurrent.thread {
                reply = client.batch("[" + listOf(tool(91, "wait", """{"text":"없음","timeoutMs":200}"""),
                    tool(92, "click", """{"snapshotId":$snapshot,"nodeId":"a"}"""),
                    tool(93, "open_app", """{"package":"org.example.notes"}"""),
                    tool(94, "screen", "{}")).joinToString(",") + "]")
            }
            waiting.await()
            // While the first call waits, the owner replaces this peer by one with full control.
            val other = OAuthPeer(port, CLAUDE).token(ALL, controls = true)
            assertTrue(oauth.canControl() && !bearer(token))
            approved.countDown()
            batch.join()
            assertEquals(emptyList<String>(), device.sent)
            assertEquals(3, Regex("cancelled").findAll(reply).count())
            assertFalse(reply.contains("저장"))
            // Signed in again but still in the old MCP session: told to begin a new one.
            LoopbackClient(port) { other }.also { it.sessionId = client.sessionId }.rpc("tools/list", "{}", 404)
            // The later peer acts in its own MCP session.
            assertEquals("sent", mcp(port, other).click().text("outcome"))
        }
    }

    @Test fun controlTokenDoesNothingWhenTheSessionItselfIsReadOnly() {
        switch = Any()
        onDevice(Device(session = false)) { port, device ->
            val mcp = mcp(port, OAuthPeer(port, CHATGPT).token(ALL, controls = true))
            assertEquals("false", mcp.call("status").text("canControl"))
            assertEquals("read_only", mcp.click().text("errorCode"))
            assertFalse("android_gesture" in mcp.tools())
            assertTrue(device.sent.isEmpty())
        }
    }

    @Test fun switchingOffEndsTheTokenAtOnceAndNothingRevivesIt() {
        val first = Any()
        switch = first
        onDevice { port, device ->
            val token = OAuthPeer(port, CLAUDE).token("phone:control phone:read", controls = true)
            val mcp = mcp(port, token)
            assertEquals("sent", mcp.click().text("outcome"))
            // Off in the middle of an action: the platform check right before sending refuses it.
            device.beforeSend = { switch = null }
            assertEquals("not_sent", mcp.click().text("outcome"))
            assertEquals(1, device.sent.size)
            mcp.rpc("tools/call", """{"name":"android_screen","arguments":{}}""", 401)
            assertNull(oauth.accessId())
            assertNull(oauth.clientName())
            assertFalse(oauth.canControl())
            for (again in listOf(Any(), first)) {
                switch = again
                mcp.rpc("tools/list", "{}", 401)
                assertFalse(bearer(token))
            }
        }
    }

    @Test fun turningTheSwitchOffAndOnUnobservedStillEndsEveryStage() = serving({ oauth }) { port ->
        switch = Any()
        // Token
        val token = OAuthPeer(port, CHATGPT).token(ALL, controls = true)
        assertTrue(bearer(token))
        switch = Any()
        assertFalse(bearer(token))
        // Issued authorization code
        val granted = OAuthPeer(port, CHATGPT)
        val code = granted.consent(ALL, controls = true)
        switch = Any()
        assertTrue(granted.exchange(code, 400).contains("invalid_grant"))
        // Request waiting for the owner
        val waiting = OAuthPeer(port, CHATGPT)
        val pin = oauth.issueCode()
        waiting.open(ALL)
        waiting.enter(pin)
        val id = requireNotNull(oauth.pending()).id
        switch = Any()
        assertNull(oauth.pending())
        assertFalse(oauth.approve(id, acceptControl = true))
        waiting.poll(403)
        // Page still open in the browser
        val form = OAuthPeer(port, CHATGPT)
        val next = oauth.issueCode()
        form.open(ALL)
        switch = Any()
        form.enter(next, 403)
        assertNull(oauth.pending())
    }

    @Test fun sessionEndExpiryAndDisconnectAreFinal() = serving({ oauth }) { port ->
        switch = Any()
        fun fresh() = OAuthPeer(port, CLAUDE).token(ALL, controls = true).also { assertTrue(bearer(it)) }
        val ended = fresh()
        active = false
        assertFalse(bearer(ended))
        assertFalse(oauth.canControl())
        active = true
        assertFalse(bearer(ended))
        assertNull(oauth.accessId())
        val expired = fresh()
        now += 599_999L
        assertTrue(bearer(expired))
        now += 1L
        assertFalse(bearer(expired))
        val disconnected = fresh()
        oauth.revokeClient()
        assertFalse(bearer(disconnected))
        val replaced = fresh()
        oauth.issueCode()
        assertFalse(bearer(replaced))
        val closed = fresh()
        oauth.close()
        assertFalse(bearer(closed))
        assertFalse(oauth.canControl())
    }

    @Test fun earlierPermissionsAreNeverWidenedByTheSwitch() = onDevice { port, device ->
        for (scope in listOf(READ, ASK)) {
            switch = null
            val peer = OAuthPeer(port, CHATGPT)
            val token = peer.token(scope)
            val mcp = mcp(port, token)
            switch = Any()
            assertTrue(bearer(token))
            assertFalse(oauth.canControl())
            assertEquals("read_only", mcp.click().text("errorCode"))
            // Requests started before the switch keep the scope they were shown with.
            switch = null
            val pin = oauth.issueCode()
            peer.open(scope)
            peer.enter(pin)
            switch = Any()
            val pending = requireNotNull(oauth.pending())
            assertFalse(pending.controls)
            assertTrue(oauth.approve(pending.id))
            val code = codeIn(peer.poll(302))
            assertTrue(peer.exchange(code, 400, ALL).contains("invalid_scope"))
            assertTrue(peer.exchange(code).contains(""""scope":"$scope""""))
            assertFalse(oauth.canControl())
        }
        // Asking again with the switch on starts a new consent; the old token does not carry over.
        val token = OAuthPeer(port, CHATGPT).token(ALL, controls = true)
        assertTrue(bearer(token) && oauth.canControl())
        assertTrue(device.sent.isEmpty())
    }

    @Test fun scopeTextIsAnExactSetInAnyOrder() = serving({ oauth }) { port ->
        switch = Any()
        val peer = OAuthPeer(port, CLAUDE)
        for (bad in listOf("", " ", "phone:control", "phone:request phone:control", "phone:control phone:control",
            "phone:read phone:control phone:control", "phone:read phone:read phone:control", "phone:read  phone:control",
            " phone:read phone:control", "phone:read phone:control ", "phone:read\tphone:control", "phone:read,phone:control",
            "phone:read phone:Control", "phone:read phone:control phone:admin", "phone:read phone:control offline_access", "phone:*", "*"))
            assertTrue(bad, peer.open(bad, 400).contains("invalid_scope"))
        // A repeated parameter is refused before its value is looked at.
        assertTrue(peer.send(peer.authorizeUrl(READ) + "&scope=" + encoded(ALL), status = 400).contains("invalid_request"))
        for (order in listOf("phone:read phone:request phone:control", "phone:control phone:request phone:read",
            "phone:request phone:control phone:read"))
            assertTrue(peer.exchange(peer.consent(order, controls = true)).contains(""""scope":"$ALL""""))
        assertTrue(peer.exchange(peer.consent("phone:control phone:read", controls = true)).contains(""""scope":"phone:read phone:control""""))
        // The exchange may repeat the approved set, never change it.
        val code = peer.consent("phone:read phone:control", controls = true)
        for (other in listOf(READ, ASK, ALL, "phone:read phone:control phone:control"))
            assertTrue(other, peer.exchange(code, 400, other).contains("invalid_scope"))
        assertTrue(peer.exchange(code, scope = "phone:control phone:read").contains("phone:control"))
        // The service that does not ask gets what it gets today.
        assertTrue(peer.exchange(peer.consent(null)).contains(""""scope":"phone:read""""))
        assertFalse(oauth.canControl())
    }

    @Test fun onlyServicesWithAVerifiedDocumentCanAskForControl() {
        switch = Any()
        val configured = Provider.values().map { StaticClient(it, "test-" + it.name, "https://example.invalid/" + it.name) }
        oauth = service(configured)
        serving({ oauth }) { port ->
            val named = listOf(CHATGPT_NAMED, CLAUDE_NAMED) + configured.map { client(it.clientId, it.redirectUri) }
            for (client in named) {
                val peer = OAuthPeer(port, client)
                val refusal = peer.open(ALL, 403)
                assertTrue(refusal.contains("확인 없는 조작을 허용하지 않습니다"))
                assertFalse(refusal.contains("csrf"))
                peer.token(ASK)
                assertTrue(oauth.canRequest())
                assertFalse(oauth.canControl())
            }
            for (unknown in listOf(client("https://example.invalid/client.json", CLAUDE_CALLBACK),
                client(CLAUDE_ID, "https://example.invalid/callback"), client(CLAUDE_ID, CHATGPT_CALLBACK),
                client("$CLAUDE_ID/", CLAUDE_CALLBACK), client(CHATGPT_ID, "$CHATGPT_CALLBACK/")))
                OAuthPeer(port, unknown).open(ALL, 400)
            // The published document no longer matches the pinned one.
            for (changed in listOf(CLAUDE_DOCUMENT.replace(CLAUDE_CALLBACK, "https://example.invalid/callback"),
                CLAUDE_DOCUMENT.replace("\"Claude\"", "\"Other\""), "{}")) {
                oauth.metadata = ChatGptMetadata { FakeHttps(it, changed) }
                assertTrue(OAuthPeer(port, CLAUDE).open(ALL, 400).contains("invalid_client"))
            }
            assertNull(oauth.pending())
        }
    }

    @Test fun trialBuildsNeverOfferControl() {
        switch = Any()
        oauth = service(trial = true)
        serving({ oauth }) { port ->
            val peer = OAuthPeer(port, CHATGPT)
            assertFalse(peer.send("/.well-known/oauth-protected-resource/mcp").contains("phone:control"))
            assertTrue(peer.open(ALL, 400).contains("invalid_scope"))
            peer.token(ASK)
            assertFalse(oauth.canControl())
        }
    }
}
