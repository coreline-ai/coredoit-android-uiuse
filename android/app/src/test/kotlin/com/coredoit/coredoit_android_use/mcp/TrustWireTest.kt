package com.coredoit.coredoit_android_use.mcp

import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.session.*
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The device side of remembering a computer, as ControlApplication wires it, without Android. */
private class Owner(port: Int) {
    val clients = TrustedClients(MemoryStore()) { wall }
    var wall = 1_800_000_000_000L
    @Volatile var session: Any? = "session-1"
    @Volatile var remember = true
    @Volatile var approve = true
    @Volatile var prompts = 0
    val access = SessionAccess({ clients.active(it) }, { clients.idOf(it) })
    val proof = BridgeProof { session != null }
    private val screen = object : ScreenPort {
        override fun read() = Screen("org.example.reader", 1, 1, emptyList(), false)
        override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome = error("read only")
        override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
    }
    private fun newToken(): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(16).also(java.security.SecureRandom()::nextBytes))
    private fun open(peer: String?, silent: String? = null) = newToken().also {
        access.hold(SessionAccess.Recipient(session, it, peer, silent = silent))
    }
    private fun prompt(peer: String?): String? {
        if (session == null) return null
        prompts++
        return if (approve) open(peer) else null
    }
    val server = LocalMcpServer(ControlEngine(screen, { session != null }, { false }, "org.example.reader", "Reader"),
        proof = proof, pair = { prompt(null) },
        trust = TrustGate(clients, { "coredoit-use.example.ts.net" }, { session }, { System.nanoTime() / 1_000_000 }) { entry, peer ->
            if (access.free(peer)) open(peer, entry.name) else null
        }, join = { _, join ->
            prompt(join.peer)?.let { token ->
                if (!remember) token
                else clients.register(join.name, join.peer) { access.wireless!!.client = it }?.let { "$token $it" } ?: token
            }
        })

    init {
        clients.onRemoved = { if (access.heldBy(it)) session = null }
        server.startOn(port) { header ->
            session != null && access.accepts(header, session, true)
        }
    }
}

class TrustWireTest {
    private val port = testPort()
    private val owner = Owner(port)
    private val init = """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}"""

    @org.junit.After fun close() = owner.server.stop()

    private fun works(token: String, status: Int = 200) { LoopbackClient(port) { token }.rpc("initialize", init, status) }

    private fun send(message: String, vararg headers: Pair<String, String>): Triple<Int, String, Map<String, List<String>>> {
        val http = URL("http://127.0.0.1:$port/internal/pair").openConnection() as HttpURLConnection
        try {
            http.requestMethod = "POST"
            http.setRequestProperty("X-Coredoit-Proof", message + "." + signed(owner.proof.encodedKey(), message))
            headers.forEach { (name, value) -> http.setRequestProperty(name, value) }
            val status = http.responseCode
            val body = (if (status == 200) http.inputStream else http.errorStream)?.readBytes() ?: ByteArray(0)
            return Triple(status, String(body), http.headerFields.filterKeys { it != null && it != "Date" }.toMap())
        } finally { http.disconnect() }
    }

    private var count = 0
    private fun random() = "%043d".format(++count)

    private fun answer(peer: String, id: String, key: String): Triple<Int, String, Map<String, List<String>>> {
        val question = send("ask.${random()}.$peer").second
        val nonce = "n".repeat(43)
        val said = listOf("coredoit-trust-v1", "client", id, question, nonce, "coredoit-use.example.ts.net").joinToString("\n")
        return send("answer.${random()}.$peer.$id.$nonce.${signed(key, said)}")
    }

    @Test(timeout = 60000) fun everyRefusalLooksAndLastsTheSame() {
        val peers = listOf('a', 'b', 'c').map(::peer)
        val (good, removed, expired) = peers.map { checkNotNull(owner.clients.register("Mac", it)).split(' ') }
        owner.clients.remove(removed[0])
        owner.wall += 29 * 86_400_000L
        assertEquals(200, answer(peers[0], good[0], good[1]).first)
        owner.wall += 2 * 86_400_000L
        val token = checkNotNull(owner.access.wireless).credential
        val attempts = listOf<() -> Triple<Int, String, Map<String, List<String>>>>(
            { answer(peers[0], good[0], "k".repeat(43)) },
            { answer(peers[1], good[0], good[1]) },
            { answer(peers[1], removed[0], removed[1]) },
            { answer(peers[2], expired[0], expired[1]) },
            { answer(peers[2], "i".repeat(22), good[1]) },
            { send("answer.${random()}.${peers[0]}.${good[0]}.${"n".repeat(43)}.${"s".repeat(43)}") },
        )
        val seen = attempts.map { attempt ->
            val began = System.nanoTime()
            attempt().also { assertTrue((System.nanoTime() - began) / 1_000_000 >= LocalMcpServer.REFUSAL_MS) }
        }
        assertEquals(setOf(Triple(403, "", seen[0].third)), seen.toSet())
        // Nothing above disturbed the live connection, and the question itself says nothing either.
        works(token)
        assertEquals(0, owner.prompts)
        val replies = peers.map { send("ask.${random()}.$it") }
        assertEquals(1, replies.map { Triple(it.first, it.second.length, it.third) }.toSet().size)
    }

    @Test fun onlyTheSignedLocalChildMayRelay() {
        val (id, key) = checkNotNull(owner.clients.register("Mac", peer('a'))).split(' ')
        for (header in listOf("Origin" to "http://127.0.0.1:$port", "Authorization" to "Bearer x", "Host" to "localhost:$port"))
            assertEquals(header.first, 403, send("ask.${random()}.${peer('a')}", header).first)
        val http = URL("http://127.0.0.1:$port/internal/pair").openConnection() as HttpURLConnection
        http.requestMethod = "POST"
        http.setRequestProperty("X-Coredoit-Proof", "ask.${random()}.${peer('a')}." + "s".repeat(43))
        assertEquals(403, http.responseCode)
        owner.session = null
        assertEquals(403, answer(peer('a'), id, key).first)
        assertEquals(403, send("pair.${random()}.123456").first)
        assertEquals(0, owner.prompts)
        assertNull(owner.access.wireless)
        owner.session = "session-1"
        // An old bridge never asks to be remembered and gets exactly one credential.
        val (status, body) = send("pair.${random()}.123456")
        assertEquals(200, status)
        assertTrue(body.matches(Regex("[A-Za-z0-9_-]{22}")))
        assertEquals(1, owner.prompts)
        assertEquals(1, owner.clients.list().size)
    }

    @Test fun removingAComputerEndsItsConnection() {
        val (status, body) = send("join.${random()}.123456.${peer('a')}.TWFj")
        assertEquals(200, status)
        val (token, id, key) = body.split(' ')
        works(token)
        owner.clients.onRemoved = null // even without the callback
        owner.clients.remove(id)
        works(token, 401)
        assertEquals(403, answer(peer('a'), id, key).first)
    }

    @Test fun removingAComputerEndsItsConnectionAlsoWhenItNeededANumber() {
        val (_, id, _) = send("join.${random()}.123456.${peer('a')}.TWFj").second.split(' ')
        // It lost its key, so the owner compares a number again and leaves "remember" off.
        owner.remember = false
        val token = send("join.${random()}.654321.${peer('a')}.TWFj").second
        assertEquals(22, token.length)
        works(token)
        assertEquals(id, owner.clients.list().single().id)
        owner.clients.remove(id)
        assertNull(owner.session)
        works(token, 401)
    }

    @Test fun removingAComputerAlsoEndsAConnectionThatDidNotSayWhoItIs() {
        val (_, id, _) = send("join.${random()}.123456.${peer('a')}.TWFj").second.split(' ')
        // Its keychain is locked or its bridge is older: only a number arrives.
        val token = send("pair.${random()}.654321").second
        works(token)
        owner.clients.remove(id)
        assertNull(owner.session)
        works(token, 401)
    }

    @Test fun aRememberedComputerNeverTakesOverAnotherOnesConnection() {
        val (first, id, key) = send("join.${random()}.123456.${peer('a')}.TWFj").second.split(' ')
        val (other, _, _) = send("join.${random()}.123456.${peer('b')}.TWFj").second.split(' ')
        works(first, 401)
        assertEquals(403, answer(peer('a'), id, key).first)
        works(other)
        // Free again, or its own connection: no number needed.
        owner.access.wireless = null
        val again = answer(peer('a'), id, key)
        assertEquals(200, again.first)
        assertEquals("Mac", owner.access.wireless!!.silent)
        assertEquals(200, answer(peer('a'), id, key).first)
        works(again.second.substringBefore(' '), 401)
        assertEquals(2, owner.prompts)
    }

    /** Python bridge, Go relay and Kotlin server together. No TLS, tailnet, keychain or Android key store. */
    @Test(timeout = 400000) fun threeRuntimesRememberOneComputer() {
        assumeTrue(System.getenv("COREDOIT_BATCH_WIRE") == "1")
        val root = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .first { File(it, "tool/smoke/trust_wire.py").isFile }
        assumeTrue(runCatching { ProcessBuilder("go", "version").start().waitFor() == 0 }.getOrDefault(false))
        val relay = File.createTempFile("pair-wire", "")
        val build = ProcessBuilder("go", "test", "-c", "-o", relay.path, ".").directory(File(root, "network"))
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val bridge = ProcessBuilder("python3", "-B", File(root, "tool/smoke/trust_wire.py").path)
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            assertTrue(build.waitFor(300, TimeUnit.SECONDS))
            assertEquals(0, build.exitValue())
            val asks = bridge.outputStream.bufferedWriter()
            val results = bridge.inputStream.bufferedReader()
            // A new relay each time, as each session starts its own; limits begin fresh.
            fun connect(computer: Int): List<String> {
                val child = ProcessBuilder(relay.path, "-test.run", "^TestTrustWire$").apply {
                    environment()["COREDOIT_TRUST_WIRE_PORT"] = port.toString()
                }.redirectError(ProcessBuilder.Redirect.INHERIT).start()
                try {
                    child.outputStream.write((owner.proof.encodedKey() + "\n").toByteArray())
                    child.outputStream.flush()
                    val ports = checkNotNull(child.inputStream.bufferedReader().lineSequence().first { it.startsWith("PORTS ") }).split(' ')
                    asks.write(ports[1 + computer] + "\n")
                    asks.flush()
                    return checkNotNull(results.readLine()).split(' ')
                } finally { child.destroyForcibly().waitFor() }
            }
            val first = connect(0)
            assertEquals(listOf("OK", "1"), first.take(2))
            assertEquals("Wire Mac", owner.clients.list().single().name)
            works(first[2])
            val second = connect(0)
            assertEquals(listOf("OK", "0"), second.take(2))
            assertEquals(1, owner.prompts)
            works(second[2])
            works(first[2], 401)
            // The same key on another computer is only a number request, which the owner declines.
            owner.approve = false
            assertEquals(listOf("NO", "1", "private_grant"), connect(1))
            assertEquals(2, owner.prompts)
            works(second[2])
            // Without a session a remembered computer gets nothing, not even a prompt.
            owner.session = null
            assertEquals("NO", connect(0)[0])
            assertEquals(2, owner.prompts)
            works(second[2], 401)
            owner.approve = true
            owner.remember = false
            owner.clients.clear()
            owner.session = "session-2"
            works(second[2], 401)
            assertEquals(listOf("OK", "1"), connect(0).take(2))
            assertEquals(3, owner.prompts)
            assertTrue(owner.clients.list().isEmpty())
        } finally {
            build.destroyForcibly()
            bridge.destroyForcibly()
            relay.delete()
        }
    }
}
