package com.coredoit.coredoit_android_use.mcp

import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.session.PrivateWindow
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class PrivateReconnectTest {
    @Test fun sameListenerRejectsExpiredBearerAndStaleEngine() {
        val port = testPort()
        var now = 0L
        val window = PrivateWindow("com.coredoit.fixture", false) { now }
        val screen = object : ScreenPort {
            override fun read() = Screen(window.target, 1, 1, emptyList(), false)
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome =
                error("read only")
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val server = LocalMcpServer(null, beginRead=window::beginRead,
            batchCloser={ window.current()?.let { g -> { window.endBatch(g) } } },
            sessionEngine = {
            val generation = window.current()
            ControlEngine(screen, { generation != null && window.current() == generation }, { false }, "com.coredoit.fixture", "Coredoit Fixture")
        })
        var token: String? = null
        val init = """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}"""
        fun connect() = LoopbackClient(port) { token }.also {
            it.rpc("initialize", init)
            it.rpc("notifications/initialized", "{}", 202)
        }
        server.startOn(port, window::authorize)
        try {
            LoopbackClient(port) { token }.rpc("initialize", init, 401)
            token = window.approve()
            val first = connect()
            assertNotNull(first.call("screen")["snapshotId"])
            now = 600000
            first.rpc("tools/list", "{}", 401)
            token = window.approve()
            assertEquals(JsonPrimitive("cancelled"), first.call("screen")["errorCode"])
            val second = connect()
            assertNotNull(second.call("screen")["snapshotId"])
            window.revoke()
            second.rpc("tools/list", "{}", 401)
            assertTrue(window.open())
            token = window.approve()
            assertNotNull(connect().call("screen")["snapshotId"])
            token = window.approve(repeatRead=true)
            val readOnly = connect()
            now += 600000
            readOnly.rpc("tools/list", "{}", 401)
            val renewed = connect()
            assertEquals(JsonPrimitive("cancelled"),readOnly.call("screen")["errorCode"])
            assertNotNull(renewed.call("screen")["snapshotId"])
            assertEquals(JsonPrimitive("batch_not_current"),readOnly.call("end_batch")["errorCode"])
            assertNotNull(renewed.call("screen")["snapshotId"])
            assertEquals(JsonPrimitive("batch_revoked"),renewed.call("end_batch")["outcome"])
            assertFalse(window.open())
            second.rpc("tools/list", "{}", 401)
        } finally {
            server.stop()
        }
    }
}
