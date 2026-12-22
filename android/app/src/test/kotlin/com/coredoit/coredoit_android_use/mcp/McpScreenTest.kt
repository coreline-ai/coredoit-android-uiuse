package com.coredoit.coredoit_android_use.mcp

import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.session.SessionManager
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class McpScreenTest {
    private val testPort = testPort()
    private val grants = SessionManager({ it == "com.coredoit.fixture" }) { 0L }
    @Test fun compactScreenKeepsWhatActionsNeed() {
        val port = object : ScreenPort {
            override fun read() = Screen("com.coredoit.fixture", 1, 1, listOf(
                Node("0","","",emptyList(),"0 0 100 100",""),
                Node("0.0","합계","합계",emptyList(),"0 0 50 10","com.coredoit.fixture:id/title"),
                Node("0.1","","더하기",listOf("click"),"0 10 50 20","android:id/button1")), false)
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean) = Outcome("sent")
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val client = LoopbackClient(testPort) { grants.token }
        val server = LocalMcpServer(ControlEngine(port, { grants.active }, { grants.control }, "com.coredoit.fixture"),
            com.coredoit.coredoit_android_use.session.ActivityLog())
        grants.start("com.coredoit.fixture", true)
        server.startOn(testPort, grants::authorize)
        try {
            client.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}""")
            client.rpc("notifications/initialized", "{}", 202)
            val compact = client.call("screen", """{"format":"compact"}""")
            val nodes = compact.getValue("nodes").jsonArray.map { it.jsonObject }
            // The layout-only root is skipped; ids of the rest are unchanged.
            assertEquals(listOf("0.0", "0.1"), nodes.map { it.getValue("id").jsonPrimitive.content })
            assertEquals(JsonPrimitive("title"), nodes[0]["resource"])
            assertNull(nodes[0]["description"])
            assertNull(nodes[0]["actions"])
            // Another package keeps its prefix, so ids are never ambiguous.
            assertEquals(JsonPrimitive("android:id/button1"), nodes[1]["resource"])
            assertEquals(JsonPrimitive("더하기"), nodes[1]["description"])
            assertEquals(JsonPrimitive("sent"), client.call("click", """{"snapshotId":${compact["snapshotId"]},"nodeId":"0.1"}""")["outcome"])
            assertEquals(JsonPrimitive("invalid_arguments"), client.call("screen", """{"format":"tiny"}""")["errorCode"])
            val full = client.call("screen")
            assertEquals(3, full.getValue("nodes").jsonArray.size)
            assertTrue(client.call("screen", """{"format":"compact"}""").toString().length < full.toString().length)
        } finally {
            grants.stop()
            server.stop()
        }
    }

    @Test fun sentActionsReturnTheSettledScreen() {
        var display = "0"
        var revision = 1L
        val port = object : ScreenPort {
            override fun read() = Screen("com.coredoit.fixture", 1, revision, listOf(
                Node("a","7","",listOf("click"),"0 0 10 10",""),
                Node("b",display,"",emptyList(),"0 10 10 20","")), false)
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
                check(allowed())
                display = if (display == "0") "7" else display + "7"
                revision++
                return Outcome("sent")
            }
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val client = LoopbackClient(testPort) { grants.token }
        val server = LocalMcpServer(ControlEngine(port, { grants.active }, { grants.control }, "com.coredoit.fixture"),
            com.coredoit.coredoit_android_use.session.ActivityLog())
        grants.start("com.coredoit.fixture", true)
        server.startOn(testPort, grants::authorize)
        try {
            client.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}""")
            client.rpc("notifications/initialized", "{}", 202)
            fun texts(reply: JsonObject) = reply.getValue("changedText").jsonArray.map { it.jsonPrimitive.content }
            val screen = client.call("screen")
            val first = client.call("click", """{"snapshotId":${screen["snapshotId"]},"nodeId":"a"}""")
            assertEquals(JsonPrimitive("sent"), first["outcome"])
            assertEquals(JsonPrimitive(true), first["treeChanged"])
            assertEquals(listOf("7"), texts(first))
            assertEquals(JsonPrimitive(false), first["moreChanges"])
            // The returned snapshot drives the next action without another screen read.
            val second = client.call("click", """{"snapshotId":${first["snapshotId"]},"nodeId":"a"}""")
            assertEquals(JsonPrimitive("sent"), second["outcome"])
            assertEquals(listOf("77"), texts(second))
            // A refused action carries no observation and nothing is sent.
            val stale = client.call("click", """{"snapshotId":${first["snapshotId"]},"nodeId":"a"}""")
            assertEquals(JsonPrimitive("stale_snapshot"), stale["errorCode"])
            assertFalse("snapshotId" in stale)
            assertEquals("77", display)
        } finally {
            grants.stop()
            server.stop()
        }
    }

    @Test fun loopbackToolContract() {
        val seen = mutableListOf<Command>()
        val port = object : ScreenPort {
            override fun read() = Screen("com.coredoit.fixture", 1, 1,
                listOf(Node("a","바다","",listOf("click","type","scroll","long_click","swipe"),"","")),false)
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
                check(allowed())
                seen.add(command)
                return Outcome("sent")
            }
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        var readOnly = true
        val client = LoopbackClient(testPort) { grants.token }
        val commands = object : AppCommands {
            override fun open() = Outcome("sent")
            override fun back() = Outcome("sent")
            override fun home() = Outcome("sent")
        }
        val log = com.coredoit.coredoit_android_use.session.ActivityLog()
        val inventory = com.coredoit.coredoit_android_use.session.InventoryGrant { 0L }
        val server = LocalMcpServer(ControlEngine(port, { grants.active },
            { grants.control && !readOnly }, "com.coredoit.fixture", "Coredoit Fixture", commands = commands), log, inventory = { inventory.take("owner") })
        grants.start("com.coredoit.fixture",true)
        server.startOn(testPort, grants::authorize)
        try {
            client.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}""")
            client.rpc("notifications/initialized", "{}", 202)
            val names = client.rpc("tools/list","{}").getValue("tools").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }
            assertEquals(setOf("android_screen","android_wait","android_click","android_type","android_scroll",
                "android_find", "android_status", "android_list_apps", "android_open_app", "android_back",
                "android_home","android_long_click","android_swipe"), names.toSet())
            val status = client.call("status")
            assertEquals(JsonPrimitive(false), status["canControl"])
            val apps = client.call("list_apps").getValue("apps").jsonArray
            assertEquals(JsonPrimitive("com.coredoit.fixture"), apps.single().jsonObject["package"])
            inventory.allow("owner", listOf(
                com.coredoit.coredoit_android_use.bridge.AppEntry("org.extra", "Extra", false, false),
                com.coredoit.coredoit_android_use.bridge.AppEntry("org.hidden", "Hidden", true, false)))
            val shared = client.call("list_apps")
            assertEquals(JsonPrimitive("com.coredoit.fixture"), shared["targetPackage"])
            assertEquals(2, shared.getValue("apps").jsonArray.size)
            assertFalse(shared.toString().contains("org.hidden"))
            assertEquals(1, client.call("list_apps").getValue("apps").jsonArray.size)
            val open = """{"package":"com.coredoit.fixture"}"""
            assertEquals(JsonPrimitive("read_only"), client.call("open_app", open)["errorCode"])
            assertTrue(log.recent().first().endsWith("android_open_app 거부"))
            assertEquals(JsonPrimitive("invalid_arguments"), client.call("find","""{"text":false}""")["errorCode"])
            val found = client.call("find", """{"text":"바다"}""")
            assertEquals(1, found.getValue("nodes").jsonArray.size)
            assertEquals(JsonPrimitive("invalid_arguments"),client.call("wait","""{"text":"바다","timeoutMs":0}""")["errorCode"])
            val screen = client.call("wait","""{"text":"바다"}""")
            fun args(frame: JsonObject, extra: String = "") =
                """{"snapshotId":${frame["snapshotId"]},"nodeId":"a"$extra}"""
            assertEquals(JsonPrimitive("read_only"),client.call("click",args(screen))["errorCode"])
            readOnly = false
            assertEquals(JsonPrimitive("sent"),client.call("click",args(screen))["outcome"])
            assertEquals(JsonPrimitive("stale_snapshot"),client.call("click",args(screen))["errorCode"])
            val typed = client.call("type",args(client.call("screen"),""","text":"바다""""))
            assertEquals(JsonPrimitive("matched"), typed["display"])
            assertEquals(JsonPrimitive("unverified"), typed["persistence"])
            assertTrue(log.recent().first().endsWith("저장 미확인"))
            client.call("scroll",args(client.call("screen"),""","direction":"forward""""))
            client.call("long_click",args(client.call("screen")))
            val fresh = client.call("screen")
            assertEquals(JsonPrimitive("invalid_arguments"), client.call("swipe",args(fresh,""","direction":"forward""""))["errorCode"])
            client.call("swipe",args(fresh,""","direction":"up""""))
            assertEquals(listOf("click","type","scroll","long_click","swipe"),seen.map { it.action })
            assertEquals("바다", seen[1].value)
            assertEquals(JsonPrimitive("blocked_app"), client.call("open_app", """{"package":"other"}""")["errorCode"])
            assertEquals(JsonPrimitive("sent"), client.call("open_app", open)["outcome"])
            for (action in listOf("home", "back")) {
                val id = client.call("screen")["snapshotId"]
                val input = """{"snapshotId":$id}"""
                assertEquals(JsonPrimitive("sent"), client.call(action, input)["outcome"])
                assertEquals(JsonPrimitive("stale_snapshot"), client.call(action, input)["errorCode"])
            }
            assertTrue(log.recent().none { it.contains("바다") || it.contains("fixture") })
            assertTrue(log.recent().any { it.endsWith("android_swipe 성공") })
            client.rpc("tools/call", """{"oversize":"${"x".repeat(66000)}"}""",413)
        } finally {
            grants.stop()
            server.stop()
        }
    }
}
