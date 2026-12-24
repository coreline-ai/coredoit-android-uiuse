package com.coredoit.coredoit_android_use.mcp

import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** A client takes back a call that is still running, over the real server. */
class CancelWireTest {
    private val pkg = "org.example.notes"
    @Volatile private var looks = 0
    private val port = testPort()
    private val screen = object : ScreenPort {
        override fun read() = Screen(pkg, 1, 1, emptyList(), false).also { looks++ }
        override fun perform(expected: Screen, command: Command, allowed: () -> Boolean) = Outcome("sent")
        override fun awaitChange(revision: Long, timeoutMs: Long) = Thread.sleep(timeoutMs)
    }
    private val server = LocalMcpServer(ControlEngine(screen, { true }, { true }, pkg))

    private fun client() = LoopbackClient(port) { "t" }.also {
        it.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}""")
        it.rpc("notifications/initialized", "{}", 202)
    }

    /** Its request is number 2 of [client]: initialize was the first. */
    private fun waiting(client: LoopbackClient): CompletableFuture<JsonObject> {
        val before = looks
        val reply = CompletableFuture.supplyAsync { client.call("wait", """{"text":"nothing","timeoutMs":8000}""") }
        while (looks < before + 2) Thread.sleep(5)
        return reply
    }

    private fun LoopbackClient.cancel(id: String) = rpc("notifications/cancelled", """{"requestId":$id}""", 202)

    @Test(timeout = 20000) fun onlyTheNamedCallOfTheSameSessionStopsAndTheNextOneRuns() {
        server.startOn(port) { it == "Bearer t" }
        try {
            val client = client()
            val other = client()
            val reply = waiting(client)
            // Another request, another session, another kind of id: none of them is this call.
            client.cancel("7")
            client.cancel("\"2\"")
            other.cancel("2")
            client.rpc("notifications/cancelled", "{}", 202)
            assertThrows(java.util.concurrent.TimeoutException::class.java) { reply.get(300, TimeUnit.MILLISECONDS) }
            val start = System.nanoTime()
            client.cancel("2")
            assertEquals(JsonPrimitive("cancelled"), reply.get(1, TimeUnit.SECONDS)["errorCode"])
            assertTrue(System.nanoTime() - start < 1_500_000_000)
            // Taking it back again changes nothing, and nothing of it reaches the calls that follow.
            client.cancel("2")
            repeat(5) { assertNotNull(client.call("screen")["snapshotId"]) }
            assertEquals(JsonPrimitive("timeout"), other.call("wait", """{"text":"nothing","timeoutMs":200}""")["errorCode"])
        } finally { server.stop() }
    }
}
