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
        val gestures = mutableListOf<String>()
        var touch = false
        val server = LocalMcpServer(engine, visuals = { if (!touch) null else object : VisualPort {
            private val ticket = Once<Geometry> { 0L }
            override fun capture(engine: ControlEngine, id: String, crop: Box?): Pair<JsonObject,ByteArray> {
                val area = Box(0,0,640,480)
                val snap = engine.consumeForCapture(id)
                assertTrue(snap.screen.nodes.isEmpty())
                ticket.issue("synthetic",Geometry(640,480,0,area,area,640,480))
                return buildJsonObject { put("frameId","synthetic") } to jpeg.copyOf()
            }
            override fun act(engine: ControlEngine, key: String, action: String, args: JsonObject,
                after: (ControlEngine.Settled) -> Unit): JsonObject {
                val point = ticket.claim(key).stroke(args,action in setOf("drag","swipe"))
                assertEquals(320,point.x1)
                assertEquals(240,point.y1)
                gestures += action
                ticket.issue(key,Geometry(640,480,0,Box(0,0,640,480),Box(0,0,640,480),640,480))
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
            assertFalse(client.rpc("tools/list","{}").toString().contains("android_frame"))
            // A session that may also touch has the frame tool, and no second picture tool next to it.
            touch = true
            client.sessionId = null
            client.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"wire","version":"1"},"capabilities":{}}""")
            client.rpc("notifications/initialized","{}",202)
            val schema = generateSequence(java.io.File(System.getProperty("user.dir"))) { it.parentFile }
                .map { it.resolve("tool/smoke/visual_tools.json") }.first { it.isFile }
            val listed = client.rpc("tools/list","{}").getValue("tools").jsonArray.associate {
                it.jsonObject.getValue("name").jsonPrimitive.content to it.jsonObject["inputSchema"]
            }
            for (tool in Json.parseToJsonElement(schema.readText()).jsonArray) {
                val name = tool.jsonObject.getValue("name").jsonPrimitive.content
                assertEquals(name,tool.jsonObject["inputSchema"],listed[name])
            }
            assertFalse("android_screenshot" in listed)
            val newId = client.call("screen").getValue("snapshotId")
            val output = client.rpc("tools/call",
                """{"name":"android_frame","arguments":{"snapshotId":$newId}}""").getValue("content").jsonArray
            assertEquals(JsonPrimitive("image"),output[1].jsonObject["type"])
            fun gesture(kind: String, more: String = "") =
                client.call("gesture","""{"frameId":"synthetic","kind":"$kind","x":320,"y":240$more}""")
            // What does not belong to the kind is refused before the frame is used.
            for ((kind, more) in listOf("tap" to ""","endX":1,"endY":1""", "double_tap" to ""","distance":9""",
                "drag" to "", "swipe" to ""","endX":330""", "scroll" to ""","direction":"up"""", "pinch" to ""))
                assertEquals(kind,JsonPrimitive("invalid_arguments"),gesture(kind,more)["errorCode"])
            assertEquals(emptyList<String>(),gestures)
            for ((kind, more) in listOf("tap" to "", "double_tap" to "", "long_press" to "",
                "drag" to ""","endX":330,"endY":200""", "swipe" to ""","endX":330,"endY":200""",
                "scroll" to ""","direction":"up","distance":50"""))
                assertEquals(kind,JsonPrimitive("sent"),gesture(kind,more)["outcome"])
            assertEquals(listOf("tap","double_tap","long_press","drag","swipe","scroll"),gestures)
            assertEquals(JsonPrimitive("stale_frame"),client.call("gesture",
                """{"frameId":"other","kind":"tap","x":320,"y":240}""")["errorCode"])
            live = false
            client.rpc("tools/call", query, 401)
        } finally { server.stop() }
    }
}
