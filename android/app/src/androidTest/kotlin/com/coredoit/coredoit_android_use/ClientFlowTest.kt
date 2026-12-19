package com.coredoit.coredoit_android_use

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import com.coredoit.coredoit_android_use.access.WindowPort
import com.coredoit.coredoit_android_use.engine.ActionConsent
import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.mcp.LocalMcpServer
import com.coredoit.coredoit_android_use.mcp.LoopbackClient
import com.coredoit.coredoit_android_use.oauth.OAuthService
import kotlinx.serialization.json.*
import java.net.Socket
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test
import org.junit.Assume.assumeTrue

/** Emulator only. Fetches public metadata, never sends credentials or follows callbacks. */
class ClientFlowTest {
    private val port = 8787
    private val oauth = OAuthService("https://example.ts.net") { true }
    private val issuer = "https://example.ts.net"
    private val verifier = "x".repeat(64)
    private val challenge = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
    private fun encode(text: String) = URLEncoder.encode(text, "UTF-8")
    private val resource = encode("$issuer/mcp")
    private val chat = "client_id=" + encode("https://chatgpt.com/oauth/client.json") + "&redirect_uri=" +
        encode("https://chatgpt.com/connector_platform_oauth_redirect")
    private val claude = "client_id=" + encode("https://claude.ai/oauth/mcp-oauth-client-metadata") + "&redirect_uri=" +
        encode("https://claude.ai/api/mcp/auth_callback")
    private var cookie = ""
    private var csrf = ""

    private fun request(path: String, post: String? = null, status: Int = 200,
        host: String = "127.0.0.1:8787"): String {
        val method = if (post == null) "GET" else "POST"
        val payload = buildString {
            append("$method $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n")
            append("X-Forwarded-Host: example.ts.net\r\nX-Forwarded-Proto: https\r\n")
            if (cookie.isNotEmpty()) append("Cookie: $cookie\r\n")
            if (post != null) {
                append("Content-Type: application/x-www-form-urlencoded\r\n")
                append("Content-Length: ${post.length}\r\n")
            }
            append("\r\n")
            if (post != null) append(post)
        }
        val response = Socket("127.0.0.1", port).use {
            it.soTimeout = 12000
            it.getOutputStream().write(payload.toByteArray())
            it.getInputStream().bufferedReader().readText()
        }
        assertEquals(response.lineSequence().first(), status.toString(), response.split(' ')[1])
        return response
    }

    private fun begin(client: String = chat) {
        val query = "$client&resource=$resource&state=a%26b&response_type=code&code_challenge_method=S256&code_challenge=$challenge"
        val page = request("/oauth/authorize?$query")
        cookie = Regex("__Host-coredoit=[A-Za-z0-9_-]+").find(page)!!.value
        csrf = Regex("""name="csrf" value="([^"]+)"""").find(page)!!.groupValues[1]
    }

    private fun pair(code: String, status: Int = 200) =
        request("/oauth/authorize", "csrf=$csrf&code=$code", status)

    private fun consent(client: String = chat, name: String = if (client == claude) "Claude" else "ChatGPT"): String {
        val pin = oauth.issueCode()
        begin(client)
        request("/oauth/authorize", "csrf=bad&code=$pin", 403)
        assertNull(oauth.pending())
        pair(pin)
        val pending = requireNotNull(oauth.pending())
        assertEquals(name, pending.name)
        assertFalse(oauth.approve("wrong"))
        assertTrue(oauth.approve(pending.id))
        assertFalse(oauth.approve(pending.id))
        val callback = request("/oauth/authorize?poll=1", status = 302)
        assertTrue(callback.contains("state=a%26b&iss=${encode(issuer)}"))
        request("/oauth/authorize?poll=1", status = 403)
        return Regex("[?]code=([A-Za-z0-9_-]+)").find(callback)!!.groupValues[1]
    }

    private fun token(code: String, client: String = chat, status: Int = 200, pkce: String = verifier) =
        request("/oauth/token", "$client&grant_type=authorization_code&resource=$resource&code=$code&code_verifier=$pkce", status)


    @Test fun chatGptMetadata() = verify(chat, "ChatGPT")
    @Test fun claudeMetadata() = verify(claude, "Claude")

    private fun verify(client: String, name: String) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveMetadata") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val info = ui.serviceInfo
        val flags = info.flags
        info.flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        ui.serviceInfo = info
        val gate = ActionConsent(android.os.SystemClock::elapsedRealtime) {
            oauth.takeIf { it.canRequest() }?.accessId()
        }
        val engine = ControlEngine(WindowPort({ true }, { ui.windows }, "com.coredoit.fixture"), { true }, { false }, "com.coredoit.fixture", "Coredoit Fixture", consent = gate)
        val server = LocalMcpServer(engine, oauth = { oauth })
        try {
            server.start(oauth::authorize)
            val code = consent(client + "&scope=" + encode("phone:read phone:request"),
                name + " · 화면 읽기 및 동작 요청 (매번 승인 필요)")
            val access = Regex("cau_[A-Za-z0-9_-]+").find(token(code, client))!!.value
            val mcp = LoopbackClient { access }
            mcp.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"fixture","version":"1"},"capabilities":{}}""")
            mcp.rpc("notifications/initialized", "{}", 202)
            assertEquals(13, mcp.rpc("tools/list","{}").getValue("tools").jsonArray.size)
            inst.targetContext.startActivity(Intent().setClassName("com.coredoit.fixture",
                "com.coredoit.fixture.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            ui.awaitPackage("com.coredoit.fixture")
            fun has(text: String): Boolean {
                repeat(10) {
                    ui.waitForIdle(300, 3000)
                    val snapshot = mcp.call("screen")
                    if (snapshot["nodes"]?.jsonArray?.any {
                        it.jsonObject["text"] == JsonPrimitive(text)
                    } == true) return true
                    if (it == 9) error("Fixture not ready " + snapshot["errorCode"])
                    Thread.sleep(200)
                }
                return false
            }
            assertTrue(has("기본 순서"))
            gate.enable(true)
            val frame = mcp.call("find", """{"text":"정렬 전환"}""")
            val node = frame.getValue("nodes").jsonArray.single().jsonObject
            val args = buildJsonObject {
                put("snapshotId", frame.getValue("snapshotId"))
                put("nodeId", node.getValue("id"))
            }
            assertEquals(JsonPrimitive("pending_approval"), mcp.call("click", args.toString())["outcome"])
            assertTrue(has("기본 순서"))
            val approval = gate.decide(gate.pending()!!.id, true)!!
            assertEquals("sent", engine.deliver(approval).outcome)
            ui.waitForIdle(500, 3500)
            assertTrue(has("역순"))
            oauth.revokeClient()
            mcp.rpc("tools/list", "{}", 401)
        } finally {
            oauth.close()
            server.stop()
            info.flags = flags
            ui.serviceInfo = info
        }
    }
}
