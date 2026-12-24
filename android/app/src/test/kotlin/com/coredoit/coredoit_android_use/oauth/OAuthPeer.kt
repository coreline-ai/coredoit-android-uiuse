package com.coredoit.coredoit_android_use.oauth

import io.ktor.server.application.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import java.net.Socket
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*

internal const val ISSUER = "https://example.ts.net"
internal fun encoded(text: String): String = URLEncoder.encode(text, "UTF-8")
internal fun client(id: String, callback: String) =
    "client_id=" + encoded(id) + "&redirect_uri=" + encoded(callback)

// How each service identifies itself: the pinned metadata document, or the older fixed name.
internal val CHATGPT = client(CHATGPT_ID, CHATGPT_CALLBACK)
internal val CLAUDE = client(CLAUDE_ID, CLAUDE_CALLBACK)
internal val CHATGPT_NAMED = client("coredoit-chatgpt", CHATGPT_CALLBACK)
internal val CLAUDE_NAMED = client("coredoit-claude", CLAUDE_CALLBACK)

/** Loopback only: the public address is a forwarded header and metadata documents are canned. */
internal fun offlineMetadata() = ChatGptMetadata {
    FakeHttps(it, if (it.toString() == CLAUDE_ID) CLAUDE_DOCUMENT else DOCUMENT)
}

internal fun serving(oauth: () -> OAuthService, test: (Int) -> Unit) {
    val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
        intercept(ApplicationCallPipeline.Setup) { if (oauth().handle(call)) finish() }
    }.start(wait = false)
    try {
        test(runBlocking { server.engine.resolvedConnectors().single().port })
    } finally {
        server.stop(100, 1000)
    }
}

/** One browser and one service, as the public relay would forward them. */
internal class OAuthPeer(private val port: Int, private val client: String) {
    val verifier = "v".repeat(64)
    val challenge: String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
    var cookie = ""
    var csrf = ""

    fun send(path: String, post: String? = null, status: Int = 200): String {
        val payload = buildString {
            append("${if (post == null) "GET" else "POST"} $path HTTP/1.1\r\nHost: 127.0.0.1:8787\r\nConnection: close\r\n")
            append("X-Forwarded-Host: example.ts.net\r\nX-Forwarded-Proto: https\r\n")
            if (cookie.isNotEmpty()) append("Cookie: $cookie\r\n")
            if (post != null) append("Content-Type: application/x-www-form-urlencoded\r\nContent-Length: ${post.length}\r\n")
            append("\r\n")
            if (post != null) append(post)
        }
        val response = Socket("127.0.0.1", port).use {
            it.soTimeout = 5000
            it.getOutputStream().write(payload.toByteArray())
            it.getInputStream().bufferedReader().readText()
        }
        if (status != 0) assertEquals(response, status.toString(), response.split(' ')[1])
        return response
    }

    fun authorizeUrl(scope: String?) = "/oauth/authorize?$client&resource=" + encoded("$ISSUER/mcp") +
        "&state=a%26b&response_type=code&code_challenge_method=S256&code_challenge=$challenge" +
        (scope?.let { "&scope=" + encoded(it) } ?: "")

    fun open(scope: String?, status: Int = 200): String {
        val page = send(authorizeUrl(scope), status = status)
        Regex("__Host-coredoit=[A-Za-z0-9_-]+").find(page)?.let { cookie = it.value }
        Regex("""name="csrf" value="([^"]+)"""").find(page)?.let { csrf = it.groupValues[1] }
        return page
    }

    fun enter(code: String, status: Int = 200) = send("/oauth/authorize", "csrf=$csrf&code=$code", status)
    fun poll(status: Int) = send("/oauth/authorize?poll=1", status = status)
    fun tokenBody(code: String, scope: String? = null) = "$client&grant_type=authorization_code&resource=" +
        encoded("$ISSUER/mcp") + "&code=$code&code_verifier=$verifier" + (scope?.let { "&scope=" + encoded(it) } ?: "")
    fun exchange(code: String, status: Int = 200, scope: String? = null) =
        send("/oauth/token", tokenBody(code, scope), status)
}

internal fun codeIn(redirect: String) = Regex("[?]code=([A-Za-z0-9_-]+)").find(redirect)!!.groupValues[1]
internal fun tokenIn(response: String) = Regex("cau_[A-Za-z0-9_-]+").find(response)!!.value

/**
 * Every answer the service gives without phone:control, with random values blanked out.
 * The recorded file was produced by the code that had no phone:control at all.
 */
internal fun transcript(create: (Boolean, Boolean) -> OAuthService): String = buildString {
    val seen = LinkedHashMap<String, String>()
    fun record(label: String, value: String) {
        val text = value.replace("\r\n", "\n")
            .replace(Regex("""(?<=__Host-coredoit=|value="|cau_|[?]code=)[A-Za-z0-9_-]{43}"""), "<random>").trimEnd()
        append("## ").append(label).append('\n')
        val same = seen[text]
        if (same == null) { seen[text] = label; append(text).append('\n') } else append("same as ").append(same).append('\n')
    }
    for ((mode, flags) in listOf("open" to (false to false), "read-only trial" to (true to false), "action trial" to (true to true))) {
        val oauth = create(flags.first, flags.second).apply { metadata = offlineMetadata() }
        serving({ oauth }) { port ->
            for (path in listOf("oauth-protected-resource", "oauth-protected-resource/mcp", "oauth-authorization-server", "openid-configuration"))
                record("$mode $path", OAuthPeer(port, CHATGPT).send("/.well-known/$path", status = 0))
            for ((name, id) in listOf("ChatGPT" to CHATGPT, "Claude" to CLAUDE, "named ChatGPT" to CHATGPT_NAMED,
                "named Claude" to CLAUDE_NAMED, "unknown" to client("https://example.invalid/client.json", CLAUDE_CALLBACK),
                "crossed" to client(CLAUDE_ID, CHATGPT_CALLBACK))) {
                for (scope in listOf(null, "", "phone:read", "phone:read phone:request", "phone:request phone:read",
                    "phone:request", "phone:read phone:read", "phone:read  phone:request", " phone:read", "phone:read phone:request phone:request",
                    "phone:write", "phone:control", "phone:read phone:control", "phone:control phone:read",
                    "phone:read phone:request phone:control", "phone:read offline_access")) {
                    oauth.revokeClient()
                    record("$mode $name authorize [$scope]", OAuthPeer(port, id).send(OAuthPeer(port, id).authorizeUrl(scope), status = 0))
                }
                for (scope in listOf(null, "phone:read", "phone:request phone:read")) {
                    val pin = oauth.issueCode()
                    val peer = OAuthPeer(port, id)
                    if (!peer.open(scope, 0).contains(" 200 ")) continue
                    val label = "$mode $name flow [$scope]"
                    record("$label wrong code", peer.enter(if (pin == "000000") "111111" else "000000", 0))
                    record("$label waiting", peer.enter(pin, 0))
                    val pending = requireNotNull(oauth.pending())
                    record("$label pending", listOf(pending.name, pending.requestsActions).toString())
                    record("$label approved", oauth.approve(pending.id).toString())
                    val redirect = peer.poll(0)
                    record("$label redirect", redirect)
                    record("$label token asks more", peer.exchange(codeIn(redirect), 0, "phone:read phone:control"))
                    val token = peer.exchange(codeIn(redirect), 0)
                    record("$label token", token)
                    record("$label token reused", peer.exchange(codeIn(redirect), 0))
                    record("$label state", listOf(oauth.authorize("Bearer " + tokenIn(token)), oauth.canRequest(), oauth.clientName()).toString())
                    record("$label revoke", peer.send("/oauth/revoke", id.substringBefore('&') + "&token=" + tokenIn(token), 0))
                    record("$label after", listOf(oauth.authorize("Bearer " + tokenIn(token)), oauth.canRequest(), oauth.clientName()).toString())
                }
            }
        }
        oauth.close()
    }
}
