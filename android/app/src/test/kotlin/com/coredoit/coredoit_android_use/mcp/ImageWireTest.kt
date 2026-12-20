package com.coredoit.coredoit_android_use.mcp

import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64
import com.coredoit.coredoit_android_use.integration.VisualPort
import com.coredoit.coredoit_android_use.text.Box
import com.coredoit.coredoit_android_use.gesture.*

/** Real authenticated MCP loopback, synthetic image source. Not a device screenshot test. */
class ImageWireTest {
    @Test fun imageApprovalRoundTripRequiresFreshSnapshotAndLiveBearer() {
        val pkg = "org.example.document"
        // Android's compile classpath excludes desktop codecs; the host JVM supplies them.
        val bitmap = Class.forName("java.awt.image.BufferedImage")
        val codec = Class.forName("javax.imageio.ImageIO")
        val int = Integer.TYPE
        val source = bitmap.getConstructor(int, int, int).newInstance(640, 480, 1)
        val pixels = java.util.Random(42).ints(640L * 480).toArray()
        bitmap.getMethod("setRGB", int, int, int, int, IntArray::class.java, int, int)
            .invoke(source, 0, 0, 640, 480, pixels, 0, 640)
        val jpeg = java.io.ByteArrayOutputStream().use {
            val write = codec.getMethod("write", Class.forName("java.awt.image.RenderedImage"),
                String::class.java, java.io.OutputStream::class.java)
            assertEquals(true, write.invoke(null, source, "jpeg", it))
            it.toByteArray()
        }
        assertTrue(jpeg.size > 65536)
        val port = testPort()
        var live = true
        val screen = object : ScreenPort {
            override fun read() = Screen(pkg, 1, 1, emptyList(), false)
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome =
                error("read only")
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val engine = ControlEngine(screen, { live }, { false }, pkg)
        var pending: String? = null
        var actions = 0
        val server = LocalMcpServer(engine, visuals = { object : VisualPort {
            private val ticket = Once<Geometry> { 0L }
            override fun capture(engine: ControlEngine, id: String, crop: Box?): Pair<JsonObject,ByteArray> {
                val area = Box(0,0,640,480)
                val snap = engine.consumeForCapture(id)
                assertTrue(snap.screen.nodes.isEmpty())
                ticket.issue("synthetic",Geometry(640,480,0,area,area,640,480))
                return buildJsonObject { put("frameId","synthetic") } to jpeg.copyOf()
            }
            override fun act(engine: ControlEngine, key: String, action: String, args: JsonObject): JsonObject {
                val point = ticket.claim(key).stroke(args,false)
                assertEquals(320,point.x1)
                assertEquals(240,point.y1)
                actions++
                return buildJsonObject { put("outcome","sent") }
            }
        } }, image = { id ->
            if (pending == id) {
                pending = null
                jpeg.copyOf()
            } else {
                pending = engine.consumeForCapture(id).snapshotId
                null
            }
        })
        server.startOn(port) { live && it == "Bearer test-token" }
        try {
            val client = LoopbackClient(port) { "test-token" }
            client.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"wire","version":"1"},"capabilities":{}}""")
            client.rpc("notifications/initialized","{}",202)
            assertTrue(client.rpc("tools/list","{}").toString().contains("android_screenshot"))
            assertEquals(JsonPrimitive(true), client.call("status")["canRequestImage"])
            val id = client.call("screen").getValue("snapshotId")
            val args = """{"snapshotId":$id}"""
            assertEquals(JsonPrimitive("pending_approval"),client.call("screenshot",args)["outcome"])
            val query = """{"name":"android_screenshot","arguments":$args}"""
            val result = client.rpc("tools/call", query).getValue("content").jsonArray
            val frame = result[1].jsonObject
            assertEquals(JsonPrimitive("image"), frame["type"])
            assertEquals(JsonPrimitive("image/jpeg"), frame["mimeType"])
            val restored = Base64.getDecoder().decode(frame.getValue("data").jsonPrimitive.content)
            assertArrayEquals(jpeg, restored)
            val decoded = codec.getMethod("read", java.io.InputStream::class.java)
                .invoke(null, restored.inputStream())
            assertEquals(640, bitmap.getMethod("getWidth").invoke(decoded))
            assertEquals(480, bitmap.getMethod("getHeight").invoke(decoded))
            val fresh = client.call("screen")
            assertEquals(id, fresh["previousScreenId"])
            assertEquals(JsonPrimitive(false), fresh["treeChanged"])
            assertEquals(JsonPrimitive("stale_snapshot"), client.call("screenshot",args)["errorCode"])
            val schema = generateSequence(java.io.File(System.getProperty("user.dir"))) { it.parentFile }
                .map { it.resolve("tool/smoke/visual_tools.json") }.first { it.isFile }
            val listed = client.rpc("tools/list","{}").getValue("tools").jsonArray.associate {
                it.jsonObject.getValue("name").jsonPrimitive.content to it.jsonObject["inputSchema"]
            }
            for (tool in Json.parseToJsonElement(schema.readText()).jsonArray) {
                val name = tool.jsonObject.getValue("name").jsonPrimitive.content
                if (name == "android_launcher") assertFalse(name in listed)
                else assertEquals(name,tool.jsonObject["inputSchema"],listed[name])
            }
            val newId = fresh.getValue("snapshotId")
            val output = client.rpc("tools/call",
                """{"name":"android_frame","arguments":{"snapshotId":$newId}}""").getValue("content").jsonArray
            assertEquals(JsonPrimitive("image"),output[1].jsonObject["type"])
            val gesture = """{"frameId":"synthetic","x":320,"y":240}"""
            assertEquals(JsonPrimitive("sent"),client.call("tap",gesture)["outcome"])
            assertEquals(JsonPrimitive("stale_frame"),client.call("tap",gesture)["errorCode"])
            assertEquals(1,actions)
            live = false
            client.rpc("tools/call", query, 401)
        } finally { server.stop() }
    }
}
