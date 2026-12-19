package com.coredoit.coredoit_android_use.oauth
import com.coredoit.coredoit_android_use.restrictSearch

import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.mcp.LocalMcpServer
import com.coredoit.coredoit_android_use.mcp.LoopbackClient
import com.coredoit.coredoit_android_use.mcp.testPort
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import io.ktor.server.application.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import java.net.Socket
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class OAuthServiceTest {
    private val issuer = "https://example.ts.net"
    private val verifier = "x".repeat(64)
    private val challenge = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
    private fun encode(text: String) = URLEncoder.encode(text, "UTF-8")
    private val resource = encode("$issuer/mcp")
    private val chat = "client_id=coredoit-chatgpt&redirect_uri=" +
        encode("https://chatgpt.com/connector_platform_oauth_redirect")
    private val claude = "client_id=coredoit-claude&redirect_uri=" +
        encode("https://claude.ai/api/mcp/auth_callback")
    private var now = 0L
    private var active = true
    private var oauth = OAuthService(issuer) { active }.apply { clock = { now } }
    private var port = 0
    private var cookie = ""
    private var csrf = ""

    private fun withServer(test: () -> Unit) {
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            intercept(ApplicationCallPipeline.Setup) {
                if (oauth.handle(call)) finish()
            }
        }.start(wait = false)
        try {
            port = runBlocking { server.engine.resolvedConnectors().single().port }
            test()
        } finally {
            server.stop(100, 1000)
        }
    }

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
            it.soTimeout = 5000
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

    @Test fun fixtureDiagnosticsSeparatePairingFromAuthenticatedUseAndRevocation() {
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        oauth = OAuthService(issuer, emptyList(), restrictedClient = true) { active }.apply {
            observe = { events.add(it.name) }
        }
        withServer {
            val result = token(consent())
            val access = Regex("cau_[A-Za-z0-9_-]+").find(result)!!.value
            assertFalse(oauth.canRequest())
            assertTrue(oauth.authorize("Bearer $access"))
            oauth.close()
            assertFalse(oauth.authorize("Bearer $access"))
            assertEquals(listOf("CODE_READY", "FORM", "AUTHORIZE_REJECTED", "PAIRED",
                "APPROVED", "REDIRECT", "AUTHORIZE_REJECTED", "TOKEN", "AUTHENTICATED", "REVOKED"), events)
        }
    }

    @Test fun onlyPairingFormUsesOriginOnlyReferrerPolicy() = withServer {
        val pin = oauth.issueCode()
        val query = "$chat&resource=$resource&state=state&response_type=code&code_challenge_method=S256&code_challenge=$challenge"
        val form = request("/oauth/authorize?$query")
        fun policy(response: String) = response.lineSequence()
            .single { it.startsWith("Referrer-Policy:", ignoreCase = true) }
            .substringAfter(':').trim()
        assertEquals("strict-origin", policy(form))
        cookie = Regex("__Host-coredoit=[A-Za-z0-9_-]+").find(form)!!.value
        csrf = Regex("""name="csrf" value="([^"]+)"""").find(form)!!.groupValues[1]
        assertEquals("strict-origin", policy(pair(if (pin == "000000") "111111" else "000000", 403)))
        assertEquals("no-referrer", policy(pair(pin)))
        assertTrue(oauth.approve(requireNotNull(oauth.pending()).id))
        assertEquals("no-referrer", policy(request("/oauth/authorize?poll=1", status = 302)))
        assertEquals("no-referrer", policy(request("/.well-known/oauth-authorization-server")))
    }

    @Test fun simulatedCimdFixtureReadIsBoundToTargetAndRevocable() {
        oauth = OAuthService(issuer, emptyList(), restrictedClient = true) { active }.apply {
            metadata = ChatGptMetadata { FakeHttps(it, DOCUMENT) }
        }
        val client = chat.replace("coredoit-chatgpt", encode(CHATGPT_ID))
        val foreground = java.util.concurrent.atomic.AtomicReference("com.coredoit.fixture")
        val screen = object : ScreenPort {
            override fun read() = Screen(foreground.get(), 1, 1, listOf(
                Node("a", "검색", "", listOf("click"), "0,0,1,1", "search")), false)
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome =
                error("Fixture read grant must never reach platform actions")
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val server = LocalMcpServer(ControlEngine(screen, { active }, { false }, "com.coredoit.fixture", "Coredoit Fixture"), oauth = { oauth })
        port = testPort()
        server.startOn(port, oauth::authorize)
        try {
            val response = token(consent(client + "&scope=phone%3Aread"), client)
            val access = Regex("cau_[A-Za-z0-9_-]+").find(response)!!.value
            val mcp = LoopbackClient(port) { access }
            mcp.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}""")
            mcp.rpc("notifications/initialized", "{}", 202)
            val status = mcp.call("status")
            assertEquals(JsonPrimitive(false), status["canControl"])
            assertEquals(JsonPrimitive(false), status["canRequestActions"])
            val frame = mcp.call("screen")
            assertEquals(JsonPrimitive("com.coredoit.fixture"), frame["package"])
            assertEquals(JsonPrimitive("검색"), frame.getValue("nodes").jsonArray.single().jsonObject["text"])
            foreground.set("com.example.other")
            assertEquals(JsonPrimitive("blocked_app"), mcp.call("screen")["errorCode"])
            oauth.revokeClient()
            mcp.rpc("tools/list", "{}", 401)
        } finally {
            oauth.close()
            server.stop()
        }
    }

    @Test fun readOnlyMcpForBothRegisteredClients() {
        val screen = object : ScreenPort {
            override fun read() = Screen("com.coredoit.fixture", 1, 1, emptyList(), false)
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome =
                error("Public write reached the platform")
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val server = LocalMcpServer(ControlEngine(screen, { active }, { false }, "com.coredoit.fixture", "Coredoit Fixture"), oauth = { oauth })
        port = testPort()
        server.startOn(port, oauth::authorize)
        try {
            for (client in listOf(chat, claude)) {
                val result = token(consent(client), client)
                val access = Regex("cau_[A-Za-z0-9_-]+").find(result)!!.value
                val mcp = LoopbackClient(port) { access }
                mcp.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}""")
                mcp.rpc("notifications/initialized", "{}", 202)
                assertTrue("tools" in mcp.rpc("tools/list", "{}"))
                assertEquals(JsonPrimitive(false), mcp.call("status")["canControl"])
                assertEquals(JsonPrimitive("read_only"), mcp.call("open_app", """{"package":"com.coredoit.fixture"}""")["errorCode"])
                oauth.issueCode()
                assertFalse(oauth.authorize("Bearer $access"))
            }
        } finally {
            oauth.close()
            server.stop()
        }
    }

    @Test fun approvedActionsAndRevocationAcrossMcp() {
        val gate = com.coredoit.coredoit_android_use.engine.ActionConsent({ now }) {
            oauth.takeIf { it.canRequest() }?.accessId()
        }
        val deliveries = mutableListOf<String>()
        val screen = object : ScreenPort {
            override fun read() = Screen("com.coredoit.fixture", 9, 1, listOf(
                Node("a", "검색", "", listOf("click","type","scroll"), "0,0,1,1", "search")), false)
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
                check(allowed())
                deliveries += command.action
                return Outcome("sent")
            }
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val engine = ControlEngine(screen, { active }, { false }, "com.coredoit.fixture", "Coredoit Fixture", consent = gate)
        val server = LocalMcpServer(engine, oauth = { oauth })
        port = testPort()
        server.startOn(port, oauth::authorize)
        try {
            for (client in listOf(chat, claude)) {
                deliveries.clear()
                val name = if (client == chat) "ChatGPT" else "Claude"
                val code = consent(client + "&scope=" + encode("phone:read phone:request"),
                    name + " · 화면 읽기 및 동작 요청 (매번 승인 필요)")
                val access = Regex("cau_[A-Za-z0-9_-]+").find(token(code, client))!!.value
                val mcp = LoopbackClient(port) { access }
                mcp.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}""")
                mcp.rpc("notifications/initialized", "{}", 202)
                assertEquals(JsonPrimitive(false), mcp.call("status")["canRequestActions"])
                gate.enable(true)
                assertEquals(JsonPrimitive(true), mcp.call("status")["canRequestActions"])
                for ((action, extra) in listOf("click" to "", "type" to ""","text":"테스트"""", "scroll" to ""","direction":"forward"""")) {
                    val frame = mcp.call("find", """{"text":"검색"}""")
                    val args = """{"snapshotId":${frame["snapshotId"]},"nodeId":"a"$extra}"""
                    val before = deliveries.size
                    assertEquals(JsonPrimitive("pending_approval"), mcp.call(action, args)["outcome"])
                    assertEquals(before, deliveries.size)
                    val item = gate.decide(gate.pending()!!.id, true)!!
                    assertEquals("sent", engine.deliver(item).outcome)
                    assertEquals(JsonPrimitive("sent"), mcp.call("status")["lastAction"])
                }
                assertEquals(listOf("click","type","scroll"), deliveries)
                oauth.revokeClient()
                assertFalse(gate.enabled())
                mcp.rpc("tools/list", "{}", 401)
            }
        } finally {
            oauth.close()
            server.stop()
        }
    }


    @Test fun retryAndResumeRemainBoundToTheBrowserTransaction() = withServer {
        val pin = oauth.issueCode()
        begin()
        val wrong = if (pin == "000000") "000001" else "000000"
        val retry = pair(wrong, 403)
        assertTrue(retry.contains("4회") && retry.contains("name=\"csrf\""))
        pair(pin)
        val pending = requireNotNull(oauth.pending())
        val original = "/oauth/authorize?$chat&resource=$resource&state=a%26b&response_type=code&code_challenge_method=S256&code_challenge=$challenge"
        assertTrue(request(original).contains("poll=1"))
        assertFalse(request(original.replace("a%26b", "changed")).contains("poll=1"))
        val originalCookie = cookie
        cookie = ""
        assertFalse(request(original).contains("poll=1"))
        cookie = originalCookie
        assertEquals(pending, oauth.pending())
        assertTrue(oauth.approve(pending.id))
        request(original, status = 302)
        request("/oauth/authorize?poll=1", status = 403)
    }

    @Test fun restrictedActionsNeverUpgradesReadOnlyOrAcceptsOtherClients() = withServer {
        oauth = OAuthService(issuer, emptyList(), restrictedClient = true, restrictedActions = true) { active }
        assertTrue(request("/.well-known/oauth-protected-resource/mcp").contains("phone:request"))
        val query = "resource=$resource&state=a&response_type=code&code_challenge_method=S256&code_challenge=$challenge"
        request("/oauth/authorize?$claude&$query", status = 400)
        request("/oauth/authorize?$chat&$query&scope=phone%3Arequest", status = 400)
        token(consent())
        assertFalse(oauth.canRequest())
    }

    @Test fun simulatedChatGptSearchNeedsSeparateApprovalsAndNewSnapshots() {
        oauth = OAuthService(issuer, emptyList(), restrictedClient = true, restrictedActions = true) { active }
        oauth.metadata = ChatGptMetadata { FakeHttps(it, DOCUMENT) }
        val client = chat.replace("coredoit-chatgpt", encode(CHATGPT_ID))
        val gate = com.coredoit.coredoit_android_use.engine.ActionConsent({ now }, restrict = ::restrictSearch) {
            oauth.takeIf { it.canRequest() }?.accessId()
        }
        val pkg = "com.coredoit.fixture"
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val portAdapter = object : ScreenPort {
            override fun read(): Screen {
                val node = when (calls.size) {
                    0 -> Node("a", "검색어 입력", "", listOf("type"), "0,0,1,1", "$pkg:id/search_query")
                    1 -> Node("b", "바다 연구소 · 부산", "", listOf("click"), "0,0,1,1", "$pkg:id/busan_row")
                    else -> Node("c", "BUSAN-02", "", emptyList(), "0,0,1,1", "$pkg:id/detail_code")
                }
                return Screen(pkg, 9, calls.size.toLong(), listOf(node), false)
            }
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
                check(allowed() && expected == read())
                calls.add(command.action)
                return Outcome("sent")
            }
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val engine = ControlEngine(portAdapter, { active }, { false }, "com.coredoit.fixture", "Coredoit Fixture", consent = gate)
        val server = LocalMcpServer(engine, oauth = { oauth })
        port = testPort()
        server.startOn(port, oauth::authorize)
        try {
            val code = consent(client + "&scope=" + encode("phone:read phone:request"),
                "ChatGPT · 화면 읽기 및 동작 요청 (매번 승인 필요)")
            val access = Regex("cau_[A-Za-z0-9_-]+").find(token(code, client))!!.value
            val mcp = LoopbackClient(port) { access }
            mcp.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}""")
            mcp.rpc("notifications/initialized", "{}", 202)
            assertFalse(engine.canRequestActions())
            gate.enable(true)
            assertEquals(JsonPrimitive(false), mcp.call("status")["canControl"])
            assertEquals(JsonPrimitive(true), mcp.call("status")["canRequestActions"])
            fun args(id: String, extra: String = ""): String {
                val frame = mcp.call("screen")
                return """{"snapshotId":${frame["snapshotId"]},"nodeId":"$id"$extra}"""
            }
            fun approve() {
                val item = gate.decide(gate.pending()!!.id, true)!!
                assertEquals("sent", engine.deliver(item).outcome)
                assertEquals("cancelled", engine.deliver(item).errorCode)
                assertEquals(JsonPrimitive("sent"), mcp.call("status")["lastAction"])
            }
            val input = args("a", ""","text":"부산"""")
            assertEquals(JsonPrimitive("pending_approval"), mcp.call("type", input)["outcome"])
            assertTrue(calls.isEmpty())
            approve()
            assertEquals(JsonPrimitive("stale_snapshot"), mcp.call("type", input)["errorCode"])
            assertEquals(JsonPrimitive("pending_approval"), mcp.call("click", args("b"))["outcome"])
            gate.decide(gate.pending()!!.id, false)
            assertEquals(JsonPrimitive("denied"), mcp.call("status")["lastAction"])
            assertEquals(listOf("type"), calls)
            assertEquals(JsonPrimitive("pending_approval"), mcp.call("click", args("b"))["outcome"])
            approve()
            assertEquals(listOf("type", "click"), calls)
            assertEquals(JsonPrimitive("BUSAN-02"),
                mcp.call("screen").getValue("nodes").jsonArray.single().jsonObject["text"])
            oauth.revokeClient()
            assertFalse(gate.enabled())
            mcp.rpc("tools/list", "{}", 401)
        } finally {
            oauth.close()
            server.stop()
        }
    }

    @Test fun fixtureScopeOnly() = withServer {
        oauth = OAuthService(issuer, emptyList(), restrictedClient = true) { active }
        for (path in listOf("oauth-authorization-server", "oauth-protected-resource/mcp")) {
            val doc = request("/.well-known/$path")
            assertTrue(doc.contains("phone:read"))
            assertFalse(doc.contains("phone:request"))
        }
        val query = "resource=$resource&state=a&response_type=code&code_challenge_method=S256&code_challenge=$challenge"
        request("/oauth/authorize?$claude&$query", status = 400)
        request("/oauth/authorize?$chat&$query&scope=" + encode("phone:read phone:request"), status = 400)
        assertTrue(token(consent()).contains("phone:read"))
    }

    @Test fun discoveryAndPkce() = withServer {
        request("/.well-known/oauth-authorization-server", host = "invalid", status = 403)
        assertTrue(request("/.well-known/oauth-authorization-server").contains("authorization_response_iss_parameter_supported"))
        assertTrue(request("/.well-known/oauth-protected-resource/mcp").contains("$issuer/mcp"))
        request("/oauth/authorize?$chat&redirect_uri=other", status = 400)
        val code = consent()
        token(code, claude, 400)
        val result = token(code)
        val access = Regex("cau_[A-Za-z0-9_-]+").find(result)!!.value
        assertFalse(oauth.authorize(access))
        assertTrue(oauth.authorize("Bearer $access"))
        token(code, status = 400)
        active = false
        assertFalse(oauth.authorize("Bearer $access"))
        oauth.close()
        active = true
        assertFalse(oauth.authorize("Bearer $access"))
    }

    @Test fun verifierExpiryAndDenial() = withServer {
        val code = consent(claude)
        token(code, claude, 400, "y".repeat(64))
        token(code, claude, 400)
        val old = consent()
        now += 60_000L
        token(old, status = 400)
        val pin = oauth.issueCode()
        begin()
        pair(pin)
        oauth.deny(requireNotNull(oauth.pending()).id)
        request("/oauth/authorize?poll=1", status = 403)
        begin()
        pair(pin, 403)
    }

    @Test fun limitsGuessesAndLifetime() = withServer {
        val pin = oauth.issueCode()
        begin()
        repeat(5) { pair(if (pin == "123456") "654321" else "123456", 403) }
        pair(pin, 403)
        val expired = oauth.issueCode()
        now += 180_000L
        begin()
        pair(expired, 403)
        assertNull(oauth.pending())
    }

    @Test fun pinnedClientAndPermissionBinding() = withServer {
        val cimd = chat.replace("coredoit-chatgpt", encode(CHATGPT_ID))
        val discovery = request("/.well-known/oauth-authorization-server")
        assertTrue(discovery.contains("client_id_metadata_document_supported"))
        assertTrue(discovery.contains("phone:request"))
        var fetched = 0
        oauth.metadata = ChatGptMetadata { fetched++; FakeHttps(it, DOCUMENT) }
        val scope = "&scope=" + encode("phone:read phone:request")
        val code = consent(cimd + scope, "ChatGPT · 화면 읽기 및 동작 요청 (매번 승인 필요)")
        assertEquals(1, fetched)
        token(code, chat, 400)
        assertNull(oauth.accessId())
        assertTrue(token(code, cimd).contains("phone:read phone:request"))
        assertTrue(oauth.canRequest())
        val access = requireNotNull(oauth.accessId())
        val next = consent()
        token(next, chat + scope, 400)
        token(next)
        assertNotEquals(access, oauth.accessId())
        assertFalse(oauth.canRequest())
        now += 600_000L
        assertNull(oauth.accessId())
    }

    @Test fun additionalStaticClientsRequireExactConfiguration() = withServer {
        val entries = Provider.values().map {
            StaticClient(it, "test-" + it.name, "https://example.invalid/test/" + it.name)
        }
        fun query(c: StaticClient) = "client_id=${c.clientId}&redirect_uri=" + encode(c.redirectUri)
        val suffix = "&resource=$resource&state=123&response_type=code&code_challenge_method=S256&code_challenge=$challenge"
        request("/oauth/authorize?" + query(entries.first()) + suffix, status = 400)
        oauth = OAuthService(issuer, entries) { true }
        for (entry in entries) {
            val q = query(entry)
            request("/oauth/authorize?" + q + "extra" + suffix, status = 400)
            token(consent(q, entry.provider.label), q)
            assertFalse(oauth.canRequest())
        }
    }

    @Test fun revocationChecksExactClientIdAndIsIdempotent() = withServer {
        val discovery = request("/.well-known/oauth-authorization-server")
        assertTrue(discovery.contains("$issuer/oauth/revoke"))
        assertTrue(discovery.contains("revocation_endpoint_auth_methods_supported"))
        val cimd = chat.replace("coredoit-chatgpt", encode(CHATGPT_ID))
        oauth.metadata = ChatGptMetadata { FakeHttps(it, DOCUMENT) }
        for (client in listOf(chat, claude, cimd)) {
            val access = Regex("cau_[A-Za-z0-9_-]+").find(token(consent(client), client))!!.value
            val registered = client.substringBefore('&')
            val other = if (client == chat) claude else chat
            assertEquals(if (client == claude) "Claude" else "ChatGPT", oauth.clientName())
            assertTrue(oauth.authorize("bearer $access"))
            request("/oauth/revoke", "token=$access", 400)
            request("/oauth/revoke", "$registered&token=$access&token=$access", 400)
            request("/oauth/revoke", "client_id=other&token=$access", 400)
            request("/oauth/revoke", other.substringBefore('&') + "&token=$access", 400)
            request("/oauth/revoke", "$registered&token=unknown")
            assertTrue(oauth.authorize("Bearer $access"))
            repeat(2) { request("/oauth/revoke", "$registered&token=$access&token_type_hint=access_token") }
            assertFalse(oauth.authorize("Bearer $access"))
            assertFalse(oauth.canRequest())
            assertNull(oauth.accessId())
            assertNull(oauth.clientName())
        }
    }

    @Test fun phoneDisconnectCancelsInFlightGrantsAndPermitsNewPairing() = withServer {
        val first = oauth.issueCode()
        begin()
        oauth.revokeClient()
        pair(first, 403)
        val next = oauth.issueCode()
        begin()
        pair(next)
        val pending = requireNotNull(oauth.pending())
        oauth.revokeClient()
        assertNull(oauth.pending())
        assertFalse(oauth.approve(pending.id))
        request("/oauth/authorize?poll=1", status = 403)
        val code = consent()
        oauth.revokeClient()
        token(code, status = 400)
        val scope = "&scope=" + encode("phone:read phone:request")
        token(consent(chat + scope, "ChatGPT · 화면 읽기 및 동작 요청 (매번 승인 필요)"))
        assertEquals("ChatGPT", oauth.clientName())
        assertTrue(oauth.canRequest())
        oauth.revokeClient()
        assertNull(oauth.clientName())
        assertNull(oauth.accessId())
        assertFalse(oauth.canRequest())
        token(consent(claude), claude)
        assertEquals("Claude", oauth.clientName())
        now += 600_000L
        assertNull(oauth.clientName())
    }

    @Test fun claudeCimdUsesOnlyItsRegisteredCallbackAndSingleResource() = withServer {
        val client = claude.replace("coredoit-claude", encode(CLAUDE_ID))
        val query = "/oauth/authorize?$client&state=example&response_type=code&code_challenge_method=S256&code_challenge=$challenge"
        var fetched = 0
        oauth.metadata = ChatGptMetadata {
            assertEquals(CLAUDE_ID, it.toString())
            fetched++
            FakeHttps(it, CLAUDE_DOCUMENT)
        }
        request(query.replace(encode(CLAUDE_CALLBACK), encode(CHATGPT_CALLBACK)), status = 400)
        for (bad in listOf("", encode(issuer), encode("$issuer/mcp/"), encode("$issuer/mcp#fragment"),
            encode("https://example.invalid/mcp"), "$resource&resource=$resource")) {
            request("$query&resource=$bad", status = 400)
        }
        assertEquals(0, fetched)
        val pin = oauth.issueCode()
        val page = request(query)
        assertEquals(1, fetched)
        cookie = Regex("__Host-coredoit=[A-Za-z0-9_-]+").find(page)!!.value
        csrf = Regex("""name="csrf" value="([^"]+)"""").find(page)!!.groupValues[1]
        pair(pin)
        val pending = requireNotNull(oauth.pending())
        assertEquals("Claude", pending.name)
        assertTrue(oauth.approve(pending.id))
        val callback = request("/oauth/authorize?poll=1", status = 302)
        assertTrue(callback.contains("$CLAUDE_CALLBACK?code="))
        val code = Regex("[?]code=([A-Za-z0-9_-]+)").find(callback)!!.groupValues[1]
        val body = "$client&grant_type=authorization_code&code=$code&code_verifier=$verifier"
        request("/oauth/token", "$body&resource=" + encode(issuer), 400)
        request("/oauth/token", "$body&resource=$resource&resource=$resource", 400)
        token(code, claude, 400)
        val response = request("/oauth/token", body)
        assertTrue(response.contains("phone:read"))
        assertFalse(response.contains("refresh_token"))
        assertFalse(oauth.canRequest())
        assertEquals("Claude", oauth.clientName())
    }
}
