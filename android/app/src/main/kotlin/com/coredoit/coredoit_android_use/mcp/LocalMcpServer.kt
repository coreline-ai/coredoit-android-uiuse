package com.coredoit.coredoit_android_use.mcp

import com.coredoit.coredoit_android_use.integration.LocalFeatures
import com.coredoit.coredoit_android_use.session.ActivityLog
import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.session.BridgeProof
import com.coredoit.coredoit_android_use.session.PairRequest
import com.coredoit.coredoit_android_use.session.TrustGate
import io.ktor.server.response.respondBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.response.respond
import io.ktor.server.request.ApplicationReceivePipeline
import io.ktor.server.request.httpMethod
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.util.AttributeKey
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.toByteArray
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities

internal class LocalMcpServer(
    private val engine: ControlEngine?,
    private val log: ActivityLog = ActivityLog(),
    private val proof: BridgeProof? = null,
    private val pair: (String) -> String? = { null },
    private val inventory: () -> List<com.coredoit.coredoit_android_use.bridge.AppEntry> = { emptyList() },
    private val local: LocalFeatures? = null,
    private val oauth: () -> com.coredoit.coredoit_android_use.oauth.OAuthService? = { null },
    private val image: ((String) -> ByteArray?)? = local?.takeIf {
        it.has(com.coredoit.coredoit_android_use.advanced.Feature.IMAGE)
    }?.let { it::image },
    private val textOwner: (() -> Any?)? = local?.takeIf {
        it.has(com.coredoit.coredoit_android_use.advanced.Feature.TEXT)
    }?.let { it::textOwner },
    // Bind termination to the authenticated generation that created this MCP session.
    private val batchCloser: (() -> (() -> Boolean)?)? = null,
    private val beginRead: ((String?) -> Boolean)? = null,
    private val visuals: () -> com.coredoit.coredoit_android_use.integration.VisualPort? = {
        if (image == null || local == null) null else local.actionOwner()?.let {
            com.coredoit.coredoit_android_use.integration.VisualSession(local,it)
        }
    },
    private val sessionFeatures: (() -> LocalFeatures)? = null,
    private val launchSession: (() -> LaunchSession)? = null,
    private val sessionEngine: (() -> ControlEngine)? = null,
    // Without these, a remembered computer is treated like any other and needs a number.
    private val trust: TrustGate? = null,
    private val join: ((String, PairRequest.Join) -> String?)? = null,
    /** Decides about a request of the computer that proved this key. Without it no such request is let in. */
    private val link: ((String, String?) -> Boolean)? = null,
    /** Who an MCP session belongs to. When it changes, every tool of the older session refuses. */
    private val peer: () -> Any? = { null },
) {
    init { require(listOfNotNull(engine, sessionEngine, launchSession).size == 1) }
    @Volatile private var shutdown: (() -> Unit)? = null
    val running: Boolean get() = shutdown != null
    private val calls = RunningCalls()

    fun start(authorize: (String?) -> Boolean) = startOn(8787, authorize)

    @Synchronized
    internal fun startOn(port: Int, authorize: (String?) -> Boolean) {
        require(port in 1..65535)
        check(!running) { "Stop the previous session first" }
        // When another app holds the port, start() below fails, and the server's own coroutine fails once more on a
        // thread of its own. Left alone that would end this whole app.
        val taken = kotlinx.coroutines.CoroutineExceptionHandler { _, failure ->
            if (failure !is java.net.BindException) Thread.currentThread().let { it.uncaughtExceptionHandler?.uncaughtException(it, failure) }
        }
        @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
        val engine = kotlinx.coroutines.GlobalScope.embeddedServer(CIO, host = "127.0.0.1", port = port, parentCoroutineContext = taken) {
            intercept(ApplicationCallPipeline.Setup) {
                val request = call.request
                if (request.local.uri == "/internal/pair") {
                    val headers = request.headers
                    val value = headers.getAll("X-Coredoit-Proof")?.singleOrNull()
                    val relayed = if (request.httpMethod.value == "POST" && value != null &&
                        headers[HttpHeaders.Origin] == null && headers[HttpHeaders.Authorization] == null &&
                        headers.getAll(HttpHeaders.Host) == listOf("127.0.0.1:$port"))
                        proof?.request(value) else null
                    val began = System.nanoTime()
                    val grant = relayed?.let { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { reply(it) } }
                    // Every refused answer takes the same time, so it cannot tell which registrations exist.
                    if (grant == null && relayed is PairRequest.Answer)
                        kotlinx.coroutines.delay(REFUSAL_MS - (System.nanoTime() - began) / 1_000_000)
                    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
                    if (grant == null) call.respond(HttpStatusCode.Forbidden)
                    else call.respondBytes(grant.toByteArray(Charsets.US_ASCII))
                    finish()
                    return@intercept
                }
                val prefix = "/internal/proof/"
                if (request.local.uri.startsWith(prefix)) {
                    val headers = request.headers
                    val valid = request.httpMethod.value == "GET" &&
                        request.local.version == "HTTP/1.1" &&
                        headers.getAll(HttpHeaders.Host) == listOf("127.0.0.1:$port") &&
                        headers[HttpHeaders.Origin] == null &&
                        headers[HttpHeaders.Authorization] == null &&
                        headers[HttpHeaders.TransferEncoding] == null &&
                        (headers.getAll(HttpHeaders.ContentLength) ?: listOf("0")) == listOf("0")
                    val answer = if (valid) proof?.answer(request.local.uri.removePrefix(prefix)) else null
                    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
                    if (answer == null) call.respond(HttpStatusCode.NotFound)
                    else call.respondBytes(answer.toByteArray(Charsets.US_ASCII))
                    finish()
                    return@intercept
                }
                if (request.local.uri.startsWith("/oauth/") || request.local.uri.startsWith("/.well-known/")) {
                    if (oauth()?.handle(call) != true) call.respond(HttpStatusCode.NotFound)
                    finish()
                    return@intercept
                }
                val header = call.request.headers.getAll(HttpHeaders.Authorization)?.singleOrNull()
                val fresh = call.request.httpMethod.value == "POST" && request.local.uri == "/mcp" &&
                    call.request.headers.getAll("Mcp-Session-Id") == null
                val from = call.request.headers.getAll(LINK)
                val allowed = if (from != null) from.singleOrNull()?.let { proof?.linked(it) }?.let { link?.invoke(it, header) } == true
                    else authorize(header) || fresh && beginRead?.invoke(header) == true && authorize(header)
                if (!allowed) {
                    call.response.headers.append(HttpHeaders.WWWAuthenticate, "Bearer")
                    call.respond(HttpStatusCode.Unauthorized)
                    finish()
                    return@intercept
                }
                // Its tools would only refuse. "Not found" is how MCP tells a client to begin a new session.
                val open = call.request.headers.getAll("Mcp-Session-Id")?.singleOrNull()
                if (open != null && stale(open)) {
                    call.respond(HttpStatusCode.NotFound)
                    finish()
                    return@intercept
                }
                if (call.request.httpMethod.value == "POST") {
                    val bytes = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                    if (bytes == null || bytes !in 1L..65536L ||
                        call.request.headers[HttpHeaders.TransferEncoding] != null) {
                        call.respond(HttpStatusCode.PayloadTooLarge)
                        finish()
                        return@intercept
                    }
                    val running = RunningCalls.Call()
                    call.attributes.put(RUNNING, running)
                    try {
                        kotlinx.coroutines.withContext(running) { proceed() }
                    } finally {
                        calls.done(running)
                    }
                }
            }
            receivePipeline.intercept(ApplicationReceivePipeline.Before) { body ->
                val running = context.attributes.getOrNull(RUNNING)
                if (running != null && body is ByteReadChannel) {
                    val bytes = body.toByteArray()
                    calls.receive(context.request.headers["Mcp-Session-Id"], bytes, running)
                    proceedWith(ByteReadChannel(bytes))
                }
            }
            install(ContentNegotiation) { json(McpJson) }
            mcpStreamableHttp(
                path = "/mcp",
                enableDnsRebindingProtection = true,
                allowedHosts = listOf("127.0.0.1:$port", "localhost:$port"),
                allowedOrigins = listOf("http://127.0.0.1:$port", "http://localhost:$port"),
            ) { newSession() }
        }

        try {
            engine.start(wait = false)
            shutdown = { engine.stop(100, 1000) }
        } catch (failure: Throwable) {
            runCatching { engine.stop(0, 1000) }
            throw failure
        }
    }

    private fun reply(request: PairRequest): String? = when (request) {
        is PairRequest.Number -> if (request.join == null || join == null) pair(request.number)
            else join.invoke(request.number, request.join)
        is PairRequest.Ask -> trust?.ask(request.peer)
        is PairRequest.Answer -> runCatching { trust?.answer(request) }.getOrNull()
    }

    @Synchronized
    fun stop() {
        val close = shutdown ?: return
        close()
        shutdown = null
    }

    private val owners = object : LinkedHashMap<String, Any>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Any>) = size > 64
    }

    /** An MCP session opened by a peer that has since been replaced. Known from its first request on. */
    private fun stale(session: String): Boolean {
        val now = peer() ?: return false
        return synchronized(owners) { owners.getOrPut(session) { now } } != now
    }

    private fun newSession(): Server {
        val server = Server(
            serverInfo = Implementation(name = "coredoit-android-use", version = com.coredoit.coredoit_android_use.BuildConfig.VERSION_NAME),
            options = ServerOptions(
                capabilities = ServerCapabilities(
                    tools = ServerCapabilities.Tools(listChanged = false),
                ),
            ),
        )
        launchSession?.let {
            server.registerLaunchTools(it(), log)
            return server
        }
        val scoped = sessionFeatures?.invoke() ?: local
        val owner = peer()
        server.registerScreenTools(scoped?.engine ?: sessionEngine?.invoke() ?: checkNotNull(engine), log, inventory, scoped, image, textOwner, visuals(), batchCloser?.invoke(),
            holdWait = { if (oauth() == null) HOLD_WAIT_MS else PUBLIC_HOLD_WAIT_MS }) { peer() == owner }
        return server
    }

    internal companion object {
        const val REFUSAL_MS = 500L
        /** Set by the link process alone, which signs it. */
        const val LINK = "X-Coredoit-Link"
        private val RUNNING = AttributeKey<RunningCalls.Call>("coredoit-running-call")
    }
}
