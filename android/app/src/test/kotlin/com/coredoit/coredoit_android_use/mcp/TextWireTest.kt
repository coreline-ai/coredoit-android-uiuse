package com.coredoit.coredoit_android_use.mcp

import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class TextWireTest {
    @Test fun actualWireSchemasAndOwnerRotation() {
        val port = testPort()
        var owner = "first"
        var page = 0
        val ui = object : ScreenPort {
            override fun read() = Screen("app", 1, page.toLong(), listOf(
                Node("0","","",listOf("scroll"),"0 0 90 100","list")
            ) + List(4) { Node("0.$it","line-${it+page}","",emptyList(),"0 ${it*10} 10 ${it*10+10}","row") },false)
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
                check(allowed() && command.action == "scroll")
                page++
                return Outcome("sent")
            }
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val engine = ControlEngine(ui,{true},{true},"app")
        val server = LocalMcpServer(engine, textOwner = { owner })
        server.startOn(port) { it == "Bearer wire-local" }
        try {
            val client = LoopbackClient(port) { "wire-local" }
            client.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"text","version":"1"},"capabilities":{}}""")
            client.rpc("notifications/initialized","{}",202)
            val listed = client.rpc("tools/list","{}").getValue("tools").jsonArray.associate {
                it.jsonObject.getValue("name").jsonPrimitive.content to it.jsonObject["inputSchema"]
            }
            val schema = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
                .map { it.resolve("tool/smoke/text_tools.json") }.first { it.isFile }
            for (tool in Json.parseToJsonElement(schema.readText()).jsonArray) {
                val name = tool.jsonObject.getValue("name").jsonPrimitive.content
                assertEquals(name, tool.jsonObject["inputSchema"], listed[name])
            }
            val uiBytes = client.call("screen").toString().toByteArray().size
            val frame = client.call("observe")
            val textBytes = frame.toString().toByteArray().size
            // Render the same four rows locally, not an unrelated JPEG or production screen.
            val bitmap = Class.forName("java.awt.image.BufferedImage")
            val int = Integer.TYPE
            val panel = bitmap.getConstructor(int,int,int).newInstance(90,100,1)
            val graphics = bitmap.getMethod("createGraphics").invoke(panel)
            val api = Class.forName("java.awt.Graphics")
            try {
                frame.getValue("text").jsonPrimitive.content.lines().forEachIndexed { index, line ->
                    api.getMethod("drawString",String::class.java,int,int).invoke(graphics,line,0,10+index*10)
                }
            } finally { api.getMethod("dispose").invoke(graphics) }
            val jpeg = java.io.ByteArrayOutputStream().use { stream ->
                Class.forName("javax.imageio.ImageIO").getMethod("write",Class.forName("java.awt.image.RenderedImage"),
                    String::class.java,java.io.OutputStream::class.java).invoke(null,panel,"jpeg",stream)
                stream.size()
            }
            assertTrue(jpeg>0)
            println("Synthetic response bytes: ui=$uiBytes text=$textBytes jpeg=$jpeg")
            assertTrue(textBytes < uiBytes)
            val id = frame.getValue("snapshotId")
            assertEquals(JsonPrimitive("line-0"),client.call("text_read",
                """{"snapshotId":$id,"nodeId":"0.0"}""")["text"])
            assertEquals(JsonPrimitive("line"),client.call("text_copy",
                """{"snapshotId":$id,"nodeId":"0.0","start":0,"end":4}""")["text"])
            assertEquals(JsonPrimitive("read_only"),client.call("text_copy",
                """{"snapshotId":$id,"nodeId":"0.0","start":0,"end":4,"destination":"clipboard"}""")["errorCode"])
            val first = client.call("collect_text",
                """{"snapshotId":$id,"nodeId":"0","direction":"forward","maxScrolls":1}""")
            val job = first.getValue("collectionId")
            val next = client.call("collect_next","""{"collectionId":$job,"cursor":${first["cursor"]}}""")
            assertEquals(JsonPrimitive("line-4"),next.getValue("items").jsonArray.single())
            assertEquals(JsonPrimitive("cancelled"),client.call("collect_stop","""{"collectionId":$job}""")["outcome"])
            owner = "second"
            assertEquals(JsonPrimitive("cancelled"),client.call("observe")["errorCode"])
        } finally { server.stop() }
    }
}
