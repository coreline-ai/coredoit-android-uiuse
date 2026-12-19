package com.coredoit.coredoit_android_use.mcp

import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.session.BridgeProof
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test

class BridgeProofTest {
    private val testPort = testPort()
    private val enabled = AtomicBoolean(true)
    private val proof = BridgeProof(enabled::get)
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val host = "127.0.0.1:$testPort"
    private fun challenge() = encoder.encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))

    private fun withServer(body: () -> Unit) {
        val blocked = object : ScreenPort {
            override fun read(): Screen = error("Unexpected read")
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome =
                error("Unexpected input")
            override fun awaitChange(revision: Long, timeoutMs: Long) = error("Unexpected wait")
        }
        val server = LocalMcpServer(ControlEngine(blocked, { false }, { false }, "com.coredoit.fixture", "Coredoit Fixture"), proof = proof)
        server.startOn(testPort) { it == "Bearer test-client" }
        try {
            body()
        } finally {
            server.stop()
        }
    }

    private fun request(nonce: String, headers: String = "Host: $host", method: String = "GET") =
        "$method /internal/proof/$nonce HTTP/1.1\r\n$headers\r\n\r\n"

    private fun Socket.send(request: String) {
        soTimeout = 5000
        getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
    }

    private fun status(request: String) = Socket("127.0.0.1", testPort).use { socket ->
        socket.send(request)
        socket.getInputStream().bufferedReader().readLine().split(' ')[1].toInt()
    }

    @Test fun proofThenAuthenticatedInitializeOnSameSocket() = withServer {
        val nonce = challenge()
        val key = Base64.getUrlDecoder().decode(proof.encodedKey())
        assertEquals(32, key.size)
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        val expected = encoder.encodeToString(mac.doFinal(nonce.toByteArray(Charsets.US_ASCII)))
        Socket("127.0.0.1", testPort).use { socket ->
            socket.send(request(nonce))
            val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
            assertTrue(input.readLine().startsWith("HTTP/1.1 200"))
            val headers = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
            assertTrue(headers.any { it.equals("Content-Length: 43", ignoreCase = true) })
            assertTrue(headers.any { it.equals("Cache-Control: no-store", ignoreCase = true) })
            val received = buildString { repeat(43) { append(input.read().toChar()) } }
            assertEquals(expected, received)
            val body = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}}"""
            socket.send("POST /mcp HTTP/1.1\r\nHost: $host\r\nOrigin: http://$host\r\nAuthorization: Bearer test-client\r\n" +
                "Content-Type: application/json\r\nAccept: application/json, text/event-stream\r\n" +
                "Content-Length: ${body.length}\r\n\r\n$body")
            assertTrue(input.readLine().startsWith("HTTP/1.1 200"))
        }
        assertEquals(404, status(request(nonce)))
        assertEquals(401, status("GET /mcp HTTP/1.1\r\nHost: $host\r\n\r\n"))
    }

    @Test fun rejectsNoncanonicalAndDisabledRequests() = withServer {
        val nonce = challenge()
        assertEquals(404, status(request(nonce, "Host: localhost:$testPort")))
        assertEquals(404, status(request(nonce, "Host: $host\r\nOrigin: http://$host")))
        assertEquals(404, status(request(nonce, method = "POST")))
        assertEquals(404, status(request(nonce + "=")))
        assertEquals(404, status(request(nonce + "?q=1")))
        assertEquals(404, status(request("A".repeat(42) + "B")))
        enabled.set(false)
        assertEquals(404, status(request(nonce)))
    }
}
