package com.coredoit.coredoit_android_use.mcp

import com.coredoit.coredoit_android_use.session.SessionManager
import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Test

class DiagnosticAuthTest {
    private val testPort = testPort()
    private fun initialize(token: String?, origin: String = "http://127.0.0.1:$testPort"): Int {
        val http = URL("http://127.0.0.1:$testPort/mcp").openConnection() as HttpURLConnection
        return try {
            http.connectTimeout = 3000
            http.readTimeout = 5000
            http.doOutput = true
            http.setRequestProperty("Content-Type", "application/json")
            http.setRequestProperty("Accept", "application/json, text/event-stream")
            http.setRequestProperty("Origin", origin)
            if (token != null) http.setRequestProperty("Authorization", "Bearer $token")
            http.outputStream.use { output ->
                output.write("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","clientInfo":{"name":"unit","version":"1"},"capabilities":{}}}""".toByteArray())
            }
            http.responseCode
        } finally {
            http.disconnect()
        }
    }

    @Test fun checksGrantBeforeProcessing() {
        val sessions = SessionManager({ it == "com.coredoit.fixture" }) { 0L }
        val blocked = object : ScreenPort {
            override fun read(): Screen = error("no screen during auth")
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome = error("unexpected action")
            override fun awaitChange(revision: Long, timeoutMs: Long) = error("unexpected wait")
        }
        val server = LocalMcpServer(ControlEngine(blocked, { false }, { false }, "com.coredoit.fixture", "Coredoit Fixture"))
        sessions.start("com.coredoit.fixture", false)
        val token = requireNotNull(sessions.token)
        server.startOn(testPort, sessions::authorize)
        try {
            assertEquals(401, initialize(null))
            assertEquals(403, initialize(token, "https://invalid.example"))
            assertEquals(200, initialize(token))
            sessions.stop()
            assertEquals(401, initialize(token))
        } finally {
            server.stop()
        }
    }
}
