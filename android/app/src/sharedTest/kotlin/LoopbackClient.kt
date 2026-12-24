package com.coredoit.coredoit_android_use.mcp

import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import java.net.HttpURLConnection
import java.net.URL

class LoopbackClient(private val port: Int = 8787, private val token: () -> String?) {
    var sessionId: String? = null
    private val id = java.util.concurrent.atomic.AtomicInteger()  // requests may be sent from several threads

    fun rpc(method: String, params: String, status: Int = 200): JsonObject {
        val http = URL("http://127.0.0.1:$port/mcp").openConnection() as HttpURLConnection
        try {
            http.readTimeout = 10000
            http.connectTimeout = 3000
            http.doOutput = true
            http.setRequestProperty("Origin", "http://127.0.0.1:$port")
            http.setRequestProperty("Authorization", "Bearer ${token()}")
            http.setRequestProperty("Content-Type", "application/json")
            http.setRequestProperty("Accept", "application/json, text/event-stream")
            sessionId?.let {
                http.setRequestProperty("Mcp-Session-Id", it)
                http.setRequestProperty("MCP-Protocol-Version", "2025-11-25")
            }
            val request = buildJsonObject {
                put("jsonrpc", "2.0")
                if (!method.startsWith("notifications/")) put("id", id.incrementAndGet())
                put("method", method)
                put("params", Json.parseToJsonElement(params))
            }
            val bytes = request.toString().toByteArray()
            http.setFixedLengthStreamingMode(bytes.size)
            http.outputStream.use { it.write(bytes) }
            assertEquals(status, http.responseCode)
            if (status != 200) return buildJsonObject {}
            if (method == "initialize") sessionId = http.getHeaderField("Mcp-Session-Id")
            val body = http.inputStream.bufferedReader().use { reader ->
                if (http.contentType.startsWith("text/event-stream")) {
                    reader.lineSequence().first { it.startsWith("data:") && it.contains("jsonrpc") }
                        .substringAfter("data:")
                } else reader.readText()
            }
            return Json.parseToJsonElement(body).jsonObject.getValue("result").jsonObject
        } finally {
            http.disconnect()
        }
    }

    /** Raw JSON-RPC batch, answered as one body or as a stream of messages. */
    fun batch(body: String): String {
        val http = URL("http://127.0.0.1:$port/mcp").openConnection() as HttpURLConnection
        try {
            http.readTimeout = 20000
            http.connectTimeout = 3000
            http.doOutput = true
            http.setRequestProperty("Origin", "http://127.0.0.1:$port")
            http.setRequestProperty("Authorization", "Bearer ${token()}")
            http.setRequestProperty("Content-Type", "application/json")
            http.setRequestProperty("Accept", "application/json, text/event-stream")
            http.setRequestProperty("Mcp-Session-Id", checkNotNull(sessionId))
            http.setRequestProperty("MCP-Protocol-Version", "2025-11-25")
            http.outputStream.use { it.write(body.toByteArray()) }
            assertEquals(200, http.responseCode)
            return http.inputStream.bufferedReader().readText()
        } finally {
            http.disconnect()
        }
    }

    fun call(name: String, args: String = "{}"): JsonObject {
        val result = rpc("tools/call", """{"name":"android_$name","arguments":$args}""")
        val text = result.getValue("content").jsonArray.single().jsonObject.getValue("text")
        return Json.parseToJsonElement(text.jsonPrimitive.content).jsonObject
    }

}
