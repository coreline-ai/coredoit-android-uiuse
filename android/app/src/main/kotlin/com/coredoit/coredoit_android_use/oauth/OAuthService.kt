package com.coredoit.coredoit_android_use.oauth

import io.ktor.http.*
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.*
import io.ktor.server.response.*
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

/** [controls]: actions without device prompts. Approve it only from a dialog that says so. */
data class Pending(val id: String, val name: String, val requestsActions: Boolean = false,
                   val controls: Boolean = false)

private data class Client(val id: String, val name: String, val redirect: String)
enum class Provider(val label: String) { GEMINI("Gemini"), GROK("Grok") }

/** Explicit operator configuration, never populated from the OAuth request. */
data class StaticClient(val provider: Provider, val clientId: String, val redirectUri: String) {
    init {
        require(clientId.matches(Regex("[A-Za-z0-9._~-]{1,256}")))
        val url = URI(redirectUri)
        require(url.scheme == "https" && url.host != null && url.userInfo == null &&
            url.fragment == null && url.query == null && url.port == -1 &&
            url.rawPath.isNotEmpty() && url.isAbsolute && url.toASCIIString() == redirectUri)
    }
}

private val knownClients = listOf(
    Client("coredoit-chatgpt", "ChatGPT", CHATGPT_CALLBACK),
    Client(CHATGPT_ID, "ChatGPT", CHATGPT_CALLBACK),
    Client("coredoit-claude", "Claude", CLAUDE_CALLBACK),
    Client(CLAUDE_ID, "Claude", CLAUDE_CALLBACK),
)
// Services whose pinned metadata document is fetched and checked before any browser flow.
private val documented = setOf(CHATGPT_ID, CLAUDE_ID)
private const val COOKIE = "__Host-coredoit"
private const val SCOPE = "phone:read"
private const val REQUEST = "phone:request"
private const val CONTROL = "phone:control"
private const val BOTH = "$SCOPE $REQUEST"

// An exact set in any order: phone:read is required; repeats, unknown names and extra spaces fail.
// Without the owner's switch phone:control is an unknown name like any other.
private fun scopeFor(value: String?, control: Boolean): String? {
    val known = if (control) listOf(SCOPE, REQUEST, CONTROL) else listOf(SCOPE, REQUEST)
    val asked = (value ?: SCOPE).split(' ')
    if (SCOPE !in asked || asked.toSet().size != asked.size || !known.containsAll(asked)) return null
    return known.filter { it in asked }.joinToString(" ")
}
private fun controls(scope: String) = CONTROL in scope.split(' ')
private val random = SecureRandom()
private val base64 = Base64.getUrlEncoder().withoutPadding()
private fun secret() = base64.encodeToString(ByteArray(32).also(random::nextBytes))
private fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
private fun matches(value: String, digest: ByteArray) = MessageDigest.isEqual(hash(value), digest)

// [lease] is the owner's switch a phone:control request was made under; null for every other scope.
private data class Flow(val client: Client, val scope: String, val id: String, val csrf: String, val state: String, val challenge: String, val until: Long, val lease: Any?)
private data class Grant(val client: Client, val scope: String, val code: ByteArray, val challenge: String, val until: Long, val lease: Any?)
private data class Reply(val body: String, val status: Int = 200, val json: Boolean = false,
    val cookie: String? = null, val location: String? = null)

private fun json(body: JsonObject) = Reply(body.toString(), json = true)
private fun failure(error: String = "invalid_request", status: Int = 400) =
    Reply(buildJsonObject { put("error", error) }.toString(), status, json = true)

private const val PAGE_STYLE = """*{box-sizing:border-box}body{margin:0;background:#0d0f12;color:#f7f7f4;font:16px/1.6 system-ui,sans-serif;word-break:keep-all}main{max-width:440px;margin:8vh auto;padding:26px}h1{font-size:16px;color:#ffd400;margin:0 0 30px}h2{font-size:25px;line-height:1.3}p{color:#c9cfda}label{font-weight:600}input,button{width:100%;border-radius:12px;padding:14px;font:inherit}input{background:#191c22;color:white;border:1px solid #737984;font:26px monospace;letter-spacing:.3em;text-align:center;margin:8px 0 18px}button{font-weight:700;background:#ffd400;color:#101215;border:0}small{display:block;margin-top:18px;color:#acb3c2}a{color:#ffd400}"""
private val styleDigest = Base64.getEncoder().encodeToString(hash(PAGE_STYLE))

private fun page(content: String, status: Int = 200, cookie: String? = null, polling: Boolean = false): Reply {
    val refresh = if (polling) """<meta http-equiv="refresh" content="2;url=/oauth/authorize?poll=1">""" else ""
    return Reply("""<!doctype html><html lang="ko"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">$refresh
        <title>Coredoit Android Use</title><style>$PAGE_STYLE</style></head><body><main>
        <h1>Coredoit Android Use</h1>
        $content</main></body></html>""", status, cookie = cookie)
}

/** One phone grant, one public PKCE client, no refresh token or persistent secrets. */
class OAuthService(
    val issuer: String,
    staticClients: List<StaticClient>,
    private val restrictedClient: Boolean = false,
    private val restrictedActions: Boolean = false,
    // The owner's separate switch for this public session: null while off, a new object each time
    // it is turned on. Every phone:control request, code and token is bound to that one object.
    private val control: () -> Any? = { null },
    private val active: () -> Boolean,
) {
    constructor(issuer: String, active: () -> Boolean) : this(issuer, emptyList(), active = active)

    internal var metadata = ChatGptMetadata()
    private val clients = if (restrictedClient) knownClients.filter { it.redirect == CHATGPT_CALLBACK }
        else knownClients + staticClients.map { Client(it.clientId, it.provider.label, it.redirectUri) }
    init {
        require(!restrictedActions || restrictedClient)
        require(clients.distinctBy { it.id }.size == clients.size)
        require(staticClients.distinctBy { it.provider }.size == staticClients.size)
        require(staticClients.none { c -> knownClients.any { it.redirect == c.redirectUri } })
    }
    private fun clientFor(p: Parameters) = clients.singleOrNull {
        it.id == p["client_id"] && it.redirect == p["redirect_uri"]
    }

    internal var clock: () -> Long = { System.nanoTime() / 1_000_000L }
    // Closed vocabulary: credentials, request strings and screen contents cannot enter diagnostics.
    internal enum class Event { FORM, CODE_READY, PAIRED, APPROVED, REDIRECT, TOKEN, AUTHENTICATED, REVOKED,
        AUTHORIZE_REJECTED, EXCHANGE_REJECTED }
    internal var observe: (Event) -> Unit = {}
    private val host = requireNotNull(URI(issuer).host)
    init { require(issuer == "https://$host") }
    private val resource = "$issuer/mcp"
    private val forms = mutableMapOf<String, Flow>()
    private var pairing: ByteArray? = null
    private var deadline = 0L
    private var remaining = 0
    private var pendingFlow: Flow? = null
    private var approved = false
    private var grant: Grant? = null
    private var bearer: ByteArray? = null
    private var bearerClient: Client? = null
    private var bearerUntil = 0L
    private var bearerLease: Any? = null
    private var requestPermission = false
    private var tokenId: String? = null

    @Synchronized fun accessId(): String? = if (live() && bearer != null) tokenId else null
    @Synchronized fun canRequest(): Boolean = accessId() != null && requestPermission
    /** The one live token holds phone:control and the switch it was approved under is still on. */
    @Synchronized fun canControl(): Boolean = accessId() != null && bearerLease != null
    @Synchronized fun clientName(): String? = if (accessId() != null) bearerClient?.name else null
    private var closed = false

    private fun clearAccess() {
        bearer = null
        bearerClient = null
        bearerUntil = 0L
        bearerLease = null
        requestPermission = false
        tokenId = null
    }

    private fun choice(): Any? = if (restrictedClient) null else control()

    private fun live(): Boolean {
        val open = !closed && active()
        // phone:control ends with its switch or session. It is never revived, nor kept as a lesser grant.
        val current = if (open) choice() else null
        fun lost(lease: Any?) = lease != null && lease !== current
        forms.entries.removeAll { lost(it.value.lease) }
        if (lost(pendingFlow?.lease)) pendingFlow = null
        if (lost(grant?.lease)) grant = null
        if (lost(bearerLease)) clearAccess()
        if (!open) return false
        val now = clock()
        forms.entries.removeAll { it.value.until <= now }
        if (deadline <= now) pairing = null
        if ((pendingFlow?.until ?: 0L) <= now) pendingFlow = null
        if ((grant?.until ?: 0L) <= now) grant = null
        if (bearerUntil <= now) clearAccess()
        return true
    }

    @Synchronized fun issueCode(): String {
        check(live())
        val code = random.nextInt(1_000_000).toString().padStart(6, '0')
        pairing = hash(code)
        remaining = 5
        deadline = clock() + 180_000L
        pendingFlow = null
        grant = null
        clearAccess()
        observe(Event.CODE_READY)
        return code
    }

    @Synchronized fun pending(): Pending? {
        if (!live() || approved) return null
        return pendingFlow?.let {
            val suffix = when {
                controls(it.scope) -> " · 확인 없이 앱 조작 (클릭·입력·화면 이미지 전송을 묻지 않고 바로 실행)"
                it.scope == BOTH -> " · 화면 읽기 및 동작 요청 (매번 승인 필요)"
                else -> ""
            }
            Pending(it.id, it.client.name + suffix, it.scope == BOTH, controls(it.scope))
        }
    }

    /** [acceptControl]: the owner saw and accepted control without prompts. Without it such a request stays unapproved. */
    @Synchronized fun approve(id: String, acceptControl: Boolean = false): Boolean {
        val item = pending()
        if (item?.id != id || item.controls && !acceptControl) return false
        approved = true
        observe(Event.APPROVED)
        return true
    }

    @Synchronized fun deny(id: String) {
        if (pendingFlow?.id == id) pendingFlow = null
    }

    @Synchronized fun authorize(header: String?): Boolean {
        if (!live() || header == null || !header.startsWith("Bearer ", ignoreCase = true) || header.length != 54) return false
        return matches(header.substring(7), bearer ?: return false).also {
            if (it) observe(Event.AUTHENTICATED)
        }
    }

    @Synchronized fun close() {
        closed = true
        revokeClient()
    }

    /** Phone-side disconnect also cancels grants which have not yet yielded a token. */
    @Synchronized fun revokeClient() {
        if (bearer != null) observe(Event.REVOKED)
        pairing = null
        deadline = 0L
        remaining = 0
        forms.clear()
        pendingFlow = null
        approved = false
        grant = null
        clearAccess()
    }

    // RFC 7009: unknown or expired tokens are idempotent successes. The optional
    // hint cannot change the token's owner or the lookup of our only token type.
    private fun revoke(p: Parameters): Reply {
        val token = p["token"]?.takeIf { it.isNotBlank() } ?: return failure()
        val client = clients.singleOrNull { it.id == p["client_id"] } ?: return failure("invalid_client")
        if ("client_secret" in p.names() || "client_assertion" in p.names()) return failure("invalid_client")
        val current = bearer
        if (current != null && matches(token, current)) {
            if (client != bearerClient) return failure("invalid_client")
            revokeClient()
        }
        return Reply("", json = true)
    }

    private fun begin(p: Parameters, cookie: String?): Reply {
        val current = choice()
        val scope = scopeFor(p["scope"], current != null) ?: return failure("invalid_scope")
        val lease = current.takeIf { controls(scope) }
        if (restrictedClient && !restrictedActions && scope != SCOPE) return failure("invalid_scope")
        val state = p["state"] ?: return failure()
        val challenge = p["code_challenge"] ?: return failure()
        val client = clientFor(p) ?: return failure()
        if (p["response_type"] != "code" || (p["response_mode"] ?: "query") != "query" ||
            p["code_challenge_method"] != "S256" || state.length !in 1..1024 ||
            !challenge.matches(Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]"))) return failure()
        if (lease != null && client.id !in documented) return page("""<h2>이 연결 방식으로는 확인 없는 조작을 허용하지 않습니다</h2>
            <p>${client.name}의 기본 연결 방식(클라이언트 신원 문서)으로 다시 등록하거나, Coredoit 앱에서 자율 모드 공개를 끄고 연결하세요.</p>""", 403)
        // The browser may reload the original URL after switching to the tablet app.
        // Resume only this exact pending transaction. Approval and PKCE still apply.
        val previous = pendingFlow
        if (previous != null && previous.id == cookie && previous.client == client &&
            previous.challenge == challenge && previous.state == state && previous.scope == scope) {
            return poll(cookie)
        }
        if (forms.size >= 32) return failure("temporarily_unavailable", 429)
        val flow = Flow(client, scope, secret(), secret(), state, challenge, clock() + 180_000L, lease)
        forms[flow.id] = flow
        return codePage(flow)
    }

    private fun codePage(flow: Flow, invalid: Boolean = false): Reply {
        if (!invalid) observe(Event.FORM)
        val client = flow.client
        val permission = if (controls(flow.scope))
            "<strong>확인 없이 앱을 조작하는 권한입니다.</strong> 연결된 AI가 선택한 앱에서 클릭·입력·스크롤·위치 동작을 바로 실행하고 화면 이미지를 받습니다. 동작마다 기기에서 다시 묻지 않습니다."
        else if (restrictedActions && flow.scope == BOTH)
            "선택한 앱 화면 읽기 및 검색 입력·클릭 요청 (동작마다 기기 승인 필요)"
        else if (flow.scope == BOTH) "선택한 앱 화면 읽기 및 동작 요청. 탐색 모드에서 허용된 스크롤 외에는 기기에서 개별 확인합니다." else "선택한 앱 화면 읽기 전용"
        val notice = if (controls(flow.scope)) """
            <p>메시지 전송·구매·삭제처럼 되돌리기 어려운 결과가 생길 수 있습니다. 이번 세션에서만 유효하고 최대 10분 뒤 끝나며 기기에서 언제든 중지할 수 있습니다. 클립보드 덮어쓰기는 계속 기기에서 확인합니다.</p>
            <p>승인 결과를 받는 곳: ${URI(client.redirect).host}</p>""" else ""
        val warning = if (invalid) """<p role="alert">코드가 일치하지 않습니다. 남은 입력 기회는 ${remaining}회입니다.</p>""" else ""
        return page("""<h2>${client.name} 연결</h2><p>$permission</p>$notice
            <p>직접 요청한 연결인지 확인하고 Coredoit 앱에서 발급한 6자리 코드를 입력하세요.</p>$warning
            <form method="post" action="/oauth/authorize">
            <input type="hidden" name="csrf" value="${flow.csrf}">
            <label>연결 코드 <input name="code" autocomplete="off" inputmode="numeric" pattern="[0-9]{6}" maxlength="6" required></label>
            <button type="submit">기기에 승인 요청</button></form>
            <small>코드는 발급 후 3분간 유효합니다. AI 채팅창에 입력하지 마세요.</small>""",
            status = if (invalid) 403 else 200, cookie = flow.id)
    }

    private fun pair(p: Parameters, cookie: String?): Reply {
        val flow = forms[cookie] ?: return failure("access_denied", 403)
        if (flow.csrf != p["csrf"] || p.names() != setOf("csrf", "code")) return failure("access_denied", 403)
        val digest = pairing ?: return page("Coredoit 앱에서 새 코드를 발급한 후 다시 시도하세요.", 403)
        remaining--
        if (!matches(p["code"].orEmpty(), digest)) {
            if (remaining > 0) return codePage(flow, invalid = true)
            pairing = null
            return page("입력 기회를 모두 사용했습니다. 기기에서 새 코드를 발급하고 다시 연결하세요.", 403)
        }
        pairing = null
        forms.clear()
        approved = false
        pendingFlow = flow.copy(until = clock() + 180_000L)
        observe(Event.PAIRED)
        return poll(cookie)
    }

    private fun poll(cookie: String?): Reply {
        val flow = pendingFlow?.takeIf { it.id == cookie }
            ?: return page("연결 요청이 거절되었거나 만료되었습니다.", 403)
        val notice = if (controls(flow.scope)) "<p><strong>승인하면 이 서비스가 확인 없이 앱을 조작합니다.</strong></p>" else ""
        if (!approved) return page("<h2>기기에서 승인해 주세요</h2>$notice<p>Coredoit 앱에서 서비스 이름과 권한을 확인하세요. 승인 후 이 페이지가 자동으로 이동합니다.</p>", polling = true)
        pendingFlow = null
        val code = secret()
        grant = Grant(flow.client, flow.scope, hash(code), flow.challenge, clock() + 60_000L, flow.lease)
        val state = URLEncoder.encode(flow.state, "UTF-8")
        val iss = URLEncoder.encode(issuer, "UTF-8")
        observe(Event.REDIRECT)
        return Reply("", 302, location = "${flow.client.redirect}?code=$code&state=$state&iss=$iss")
    }

    private fun exchange(p: Parameters): Reply {
        val client = clientFor(p) ?: return failure()
        if (p["grant_type"] != "authorization_code" ||
            "client_secret" in p.names() || "client_assertion" in p.names()) return failure()
        val current = grant ?: return failure("invalid_grant")
        if (p["scope"] != null && scopeFor(p["scope"], current.lease != null) != current.scope) return failure("invalid_scope")
        if (client != current.client || !matches(p["code"].orEmpty(), current.code)) return failure("invalid_grant")
        grant = null
        val verifier = p["code_verifier"].orEmpty()
        if (!verifier.matches(Regex("[A-Za-z0-9._~-]{43,128}")) ||
            base64.encodeToString(hash(verifier)) != current.challenge) return failure("invalid_grant")
        val token = "cau_" + secret()
        tokenId = secret()
        requestPermission = current.scope == BOTH
        bearerClient = current.client
        bearerLease = current.lease
        bearer = hash(token)
        bearerUntil = clock() + 600_000L
        observe(Event.TOKEN)
        return json(buildJsonObject {
            put("access_token", token)
            put("token_type", "Bearer")
            put("expires_in", 600)
            put("scope", current.scope)
        })
    }

    private fun JsonObjectBuilder.scopes() = putJsonArray("scopes_supported") {
        add(SCOPE)
        if (!restrictedClient || restrictedActions) add(REQUEST)
        if (choice() != null) add(CONTROL)
    }

    @Synchronized private fun route(path: String, post: Boolean, p: Parameters, cookie: String?): Reply {
        if (!live()) return failure("access_denied", 403)
        if (p.names().any { p.getAll(it)?.size != 1 }) return failure()
        // RFC 8707 permits the server to choose a default. There is exactly one
        // resource per issuer. Never infer an audience from Host or a client URL.
        if ("resource" in p.names() && p["resource"] != resource) return failure("invalid_target")
        if (post) return when (path) {
            "/oauth/authorize" -> pair(p, cookie)
            "/oauth/token" -> exchange(p)
            "/oauth/revoke" -> revoke(p)
            else -> failure()
        }
        return when (path) {
            "/.well-known/oauth-protected-resource", "/.well-known/oauth-protected-resource/mcp" ->
                json(buildJsonObject {
                    put("resource", resource)
                    putJsonArray("authorization_servers") { add(issuer) }
                    scopes()
                    putJsonArray("bearer_methods_supported") { add("header") }
                })
            "/.well-known/oauth-authorization-server" -> json(buildJsonObject {
                put("issuer", issuer)
                put("authorization_response_iss_parameter_supported", true)
                put("client_id_metadata_document_supported", true)
                put("authorization_endpoint", "$issuer/oauth/authorize")
                put("token_endpoint", "$issuer/oauth/token")
                put("revocation_endpoint", "$issuer/oauth/revoke")
                putJsonArray("revocation_endpoint_auth_methods_supported") { add("none") }
                scopes()
                putJsonArray("response_types_supported") { add("code") }
                putJsonArray("response_modes_supported") { add("query") }
                putJsonArray("grant_types_supported") { add("authorization_code") }
                putJsonArray("code_challenge_methods_supported") { add("S256") }
                putJsonArray("token_endpoint_auth_methods_supported") { add("none") }
            })
            "/oauth/authorize" -> if (p["poll"] == "1") poll(cookie) else begin(p, cookie)
            else -> failure("invalid_request", 404)
        }
    }

    private suspend fun process(call: ApplicationCall, path: String): Reply {
        val req = call.request
        val h = req.headers
        if (h.getAll("Host") != listOf("127.0.0.1:8787") ||
            h.getAll("X-Forwarded-Host") != listOf(host) || h.getAll("X-Forwarded-Proto") != listOf("https") ||
            h["Authorization"] != null || h["Transfer-Encoding"] != null ||
            (h["Origin"] != null && h.getAll("Origin") != listOf(issuer))) return failure("access_denied", 403)
        if (req.local.uri.length > 16384) return failure("invalid_request", 413)
        val post = req.httpMethod == HttpMethod.Post
        val p = if (post) {
            val size = h.getAll("Content-Length")?.singleOrNull()?.toLongOrNull()
            if (size == null || size !in 1L..16384L) return failure("invalid_request", 413)
            if (req.local.uri.contains('?') || req.contentType().withoutParameters() != ContentType.Application.FormUrlEncoded) {
                return failure()
            }
            call.receiveParameters()
        } else {
            if (req.httpMethod != HttpMethod.Get || (h["Content-Length"] ?: "0") != "0") return failure()
            req.queryParameters
        }
        // Verify before creating any browser flow. The grant binds the verified client at exchange.
        val id = p["client_id"].orEmpty()
        if (!post && path == "/oauth/authorize" && id in documented) {
            if (clientFor(p) == null || p.names().any { p.getAll(it)?.size != 1 }) return failure()
            if ("resource" in p.names() && p["resource"] != resource) return failure("invalid_target")
            if (!synchronized(this) { live() } || !metadata.verify(id)) return failure("invalid_client")
        }
        return route(path, post, p, req.cookies[COOKIE])
    }

    suspend fun handle(call: ApplicationCall): Boolean {
        val path = call.request.local.uri.substringBefore('?')
        if (!path.startsWith("/oauth/") && !path.startsWith("/.well-known/")) return false
        val reply = try {
            process(call, path)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failure()
        }
        if (reply.status >= 400) when (path) {
            "/oauth/authorize" -> observe(Event.AUTHORIZE_REJECTED)
            "/oauth/token" -> observe(Event.EXCHANGE_REJECTED)
        }
        val h = call.response.headers
        h.append("Cache-Control", "no-store")
        h.append("Content-Security-Policy", "default-src 'none'; style-src 'sha256-$styleDigest'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'")
        // Chromium can send Origin: null on form POST with no-referrer. Keep
        // exact issuer checks, and never send the OAuth path or query as Referer.
        val pairingForm = path == "/oauth/authorize" && reply.cookie != null
        h.append("Referrer-Policy", if (pairingForm) "strict-origin" else "no-referrer")
        reply.cookie?.let { h.append("Set-Cookie", "$COOKIE=$it; Path=/; Max-Age=360; Secure; HttpOnly; SameSite=Strict") }
        reply.location?.let { h.append("Location", it) }
        val type = if (reply.json) ContentType.Application.Json else ContentType.Text.Html
        call.respondText(reply.body, type, HttpStatusCode.fromValue(reply.status))
        return true
    }
}
