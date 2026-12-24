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
    @Test fun findCarriesTheControlAndTheListsOverTheWire() {
        val port = object : ScreenPort {
            override fun read() = Screen("com.coredoit.fixture", 1, 1, listOf(
                Node("0","","",listOf("scroll"),"0 0 100 100",""),
                Node("0.1","","",listOf("click"),"0 10 100 20","",checked="on"),
                Node("0.1.0","알림","",emptyList(),"0 10 50 20","")), false)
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
            val hit = client.call("find", """{"text":"알림"}""")
            assertEquals(Json.parseToJsonElement("""{"id":"0.1","checked":"on","actions":["click"],"bounds":"0 10 100 20"}"""),
                hit.getValue("nodes").jsonArray.single().jsonObject["control"])
            assertNull(hit["lists"])
            assertEquals(JsonPrimitive("invalid_node"), client.call("scroll",
                """{"snapshotId":${hit["snapshotId"]},"nodeId":"0","direction":"forward"}""")["errorCode"])
            assertEquals(JsonPrimitive("sent"), client.call("click", """{"snapshotId":${hit["snapshotId"]},"nodeId":"0.1"}""")["outcome"])
            assertEquals(Json.parseToJsonElement("""[{"id":"0","bounds":"0 0 100 100"}]"""),
                client.call("find", """{"text":"없는 글자"}""")["lists"])
        } finally {
            grants.stop()
            server.stop()
        }
    }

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
            assertNull(client.call("find", """{"text":"합계"}""").getValue("nodes").jsonArray.single().jsonObject["control"])
            assertTrue(client.call("screen", """{"format":"compact"}""").toString().length < full.toString().length)
        } finally {
            grants.stop()
            server.stop()
        }
    }

    /** Apps replace pages and list items without opening a window; then the ids are what the caller needs. */
    @Test fun aNewPageInTheSameWindowComesAlongButAChangedDisplayDoesNot() {
        val target = "com.coredoit.fixture"
        fun button(id: String, text: String, resource: String = "") = Node(id, text, "", listOf("click"), "0 0 10 10", resource)
        val keys = List(5) { button("k$it", "$it") }
        fun field(text: String) = Node("f", text, "", listOf("click", "type"), "0 0 10 10", "")
        fun result(text: String) = Node("r", text, "", emptyList(), "0 0 10 10", "")
        var page = keys + field("") + result("")
        var next = page
        var revision = 1L
        val port = object : ScreenPort {
            override fun read() = Screen(target, 1, revision, page, false)
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome { page = next; revision++; return Outcome("sent") }
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val client = LoopbackClient(testPort) { grants.token }
        val server = LocalMcpServer(ControlEngine(port, { grants.active }, { grants.control }, target),
            com.coredoit.coredoit_android_use.session.ActivityLog())
        grants.start(target, true)
        server.startOn(testPort, grants::authorize)
        try {
            client.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}""")
            client.rpc("notifications/initialized", "{}", 202)
            fun click(to: List<Node>): JsonObject {
                page = keys + field("") + result("")
                val id = client.call("screen")["snapshotId"]
                next = to
                return client.call("click", """{"snapshotId":$id,"nodeId":"k0"}""")
            }
            // What was typed, its result, and up to two buttons that change their name with it.
            val typed = click(listOf(button("k0", "AC"), button("k1", "=")) + keys.drop(2) + field("7") + result("7"))
            assertFalse("nodes" in typed)
            assertEquals(4, typed.getValue("changedText").jsonArray.size)
            // List items replaced in place, a page with other buttons, a section that opened.
            for (to in listOf(List(5) { button("k$it", "항목 $it") } + field("") + result(""),
                    listOf(button("k0", "0", "save")) + keys.drop(1) + field("") + result(""),
                    keys + field("") + result("") + button("k9", "더 보기"))) {
                val reply = click(to)
                assertEquals(to.count { it.text.isNotEmpty() || it.actions.isNotEmpty() }, reply.getValue("nodes").jsonArray.size)
                assertFalse("changedText" in reply || "windowChanged" in reply || "nodeIdsMoved" in reply)
            }
            // Fewer buttons than before: nothing the caller does not know.
            assertFalse("nodes" in click(keys.take(3) + field("") + result("")))
        } finally {
            grants.stop()
            server.stop()
        }
    }

    /** The shortest form, and the form of a screen that comes along with another answer. */
    @Test fun linesHoldOneNodeEachAndNewScreensFollowTheFormLastAsked() {
        val target = "com.coredoit.fixture"
        var window = 1
        var big = false
        var truncated = false
        val port = object : ScreenPort {
            override fun read() = Screen(target, window, 1, listOf(
                Node("0","","",emptyList(),"0 0 100 100",""),
                Node("0.0","합계 \"3\"\n0.9 \"송금\" click","합계",emptyList(),"0 0 50 10","$target:id/title"),
                Node("0.1","","더하기",listOf("click","long_click"),"0 10 50 20","android:id/button1"),
                Node("0.2","알림","알림",listOf("click"),"0 20 50 30","",checked="off")) +
                (if (big) List(200) { Node("1.$it","긴 줄 $it 입니다 ".repeat(4),"",emptyList(),"0 30 50 40","") } else emptyList()), truncated)
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome { window++; return Outcome("sent") }
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val client = LoopbackClient(testPort) { grants.token }
        val server = LocalMcpServer(ControlEngine(port, { grants.active }, { grants.control }, target),
            com.coredoit.coredoit_android_use.session.ActivityLog())
        grants.start(target, true)
        server.startOn(testPort, grants::authorize)
        try {
            client.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}""")
            client.rpc("notifications/initialized", "{}", 202)
            fun parts(name: String, args: String) = client.rpc("tools/call", """{"name":"android_$name","arguments":$args}""")
                .getValue("content").jsonArray.map { it.jsonObject.getValue("text").jsonPrimitive.content }
            fun head(parts: List<String>) = Json.parseToJsonElement(parts[0]).jsonObject
            // An app's own line breaks and quotes stay inside its words: they never look like another node.
            val lines = """
                0.0 "합계 \"3\"\n0.9 \"송금\" click" desc="합계" #title
                0.1 desc="더하기" click,long_click #android:id/button1
                0.2 "알림" off click""".trimIndent()
            val before = parts("click", """{"snapshotId":${client.call("screen")["snapshotId"]},"nodeId":"0.1"}""")
            assertEquals(1, before.size)
            // Asked for in full: what comes along is compact.
            assertEquals(3, head(before).getValue("nodes").jsonArray.size)
            val screen = parts("screen", """{"format":"lines"}""")
            assertEquals(lines, screen[1])
            assertFalse("nodes" in head(screen))
            assertEquals(JsonPrimitive(target), head(screen)["package"])
            val moved = parts("click", """{"snapshotId":${head(screen)["snapshotId"]},"nodeId":"0.1"}""")
            assertEquals(lines, moved[1])
            assertEquals(setOf("outcome", "snapshotId", "treeChanged", "windowChanged"), head(moved).keys)
            assertEquals(lines, parts("wait", """{"text":"알림"}""")[1])
            truncated = true
            assertEquals(JsonPrimitive(true), head(parts("click", """{"snapshotId":${head(parts("screen", """{"format":"lines"}"""))["snapshotId"]},"nodeId":"0.1"}"""))["truncated"])
            truncated = false
            // Too large to come along unasked: it says so by what is there, the words and no nodes.
            big = true
            val large = parts("click", """{"snapshotId":${head(parts("screen", """{"format":"lines"}"""))["snapshotId"]},"nodeId":"0.1"}""")
            assertEquals(1, large.size)
            assertEquals(JsonPrimitive(true), head(large)["windowChanged"])
            assertTrue("changedText" in head(large) && "nodes" !in head(large))
            assertEquals(203, parts("screen", """{"format":"lines"}""")[1].lines().size)
        } finally {
            grants.stop()
            server.stop()
        }
    }

    /** A refusal is the last word on the old screen and the first on the new one. */
    @Test fun aRefusalForAChangedScreenSaysWhatChangedAndGivesAUsableId() {
        val target = "com.coredoit.fixture"
        val key = Node("a","7","",listOf("click"),"0 0 10 10","")
        val display = Node("b","0","",emptyList(),"0 10 10 20","")
        val switch = Node("c","","",listOf("click"),"0 20 10 30","sw",checked="off")
        var screen = Screen(target, 1, 1, listOf(key, display, switch), false)
        val sent = mutableListOf<String>()
        val port = object : ScreenPort {
            override fun read() = screen
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
                sent.add(command.nodeId)
                return Outcome("sent")
            }
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val commands = object : AppCommands {
            override fun open() = Outcome("sent")
            override fun back() = Outcome("sent")
            override fun home() = Outcome("sent")
        }
        val client = LoopbackClient(testPort) { grants.token }
        val server = LocalMcpServer(ControlEngine(port, { grants.active }, { grants.control }, target, commands = commands),
            com.coredoit.coredoit_android_use.session.ActivityLog())
        grants.start(target, true)
        server.startOn(testPort, grants::authorize)
        try {
            client.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}""")
            client.rpc("notifications/initialized", "{}", 202)
            fun json(text: String) = Json.parseToJsonElement(text)
            fun click(id: JsonElement?, node: String = "a") = client.call("click", """{"snapshotId":$id,"nodeId":"$node"}""")
            fun change(window: Int = 1, vararg nodes: Node) { screen = Screen(target, window, screen.revision + 1, nodes.toList(), false) }
            val first = client.call("screen")["snapshotId"]
            change(1, key, display.copy(text = "=12"), switch.copy(checked = "on"))
            val late = click(first)
            assertEquals(json("""{"outcome":"not_sent","errorCode":"stale_snapshot","snapshotId":${late["snapshotId"]},
                "treeChanged":true,"changedText":["=12"],"changedState":[{"id":"c","checked":"on"}],"node":"same"}"""), late)
            assertEquals(emptyList<String>(), sent)
            // The AI decides again; its new command is checked like any other.
            assertEquals(JsonPrimitive("sent"), click(late["snapshotId"])["outcome"])
            assertEquals(listOf("a"), sent)
            // Spent on a sent click: a repeat gets no new id, or a lost answer could become a second click.
            assertEquals(json("""{"outcome":"not_sent","errorCode":"stale_snapshot"}"""), click(late["snapshotId"]))
            assertEquals(json("""{"outcome":"not_sent","errorCode":"stale_snapshot"}"""), click(JsonPrimitive("made-up")))
            // Only the event counter moved: nothing changed, so the click goes through.
            var id = client.call("screen")["snapshotId"]
            change(1, *screen.nodes.toTypedArray())
            val quiet = click(id)
            assertEquals(JsonPrimitive("sent"), quiet["outcome"])
            assertEquals(JsonPrimitive(false), quiet["treeChanged"])
            assertEquals(listOf("a", "a"), sent)
            sent.removeAt(1)
            change(1, key.copy(bounds = "0 5 10 15"), display)
            assertEquals(JsonPrimitive("changed"), click(quiet["snapshotId"])["node"])
            // An older screen the AI still holds is compared with that one, not with the last.
            id = client.call("screen")["snapshotId"]
            // The newer id it also holds stays valid, for every node on the screen.
            val found = client.call("find", """{"text":"0"}""")["snapshotId"]
            val older = click(id)
            assertEquals(JsonPrimitive("same"), older["node"])
            assertEquals(found, older["snapshotId"])
            assertEquals(JsonPrimitive("sent"), click(found)["outcome"])
            assertEquals(listOf("a", "a"), sent)
            sent.removeAt(1)
            id = client.call("screen")["snapshotId"]
            change(2, display.copy(text = "다른 창"))
            val other = client.call("back", """{"snapshotId":$id}""")
            assertEquals(JsonPrimitive("stale_snapshot"), other["errorCode"])
            assertEquals(JsonPrimitive(true), other["windowChanged"])
            assertFalse("node" in other)
            // Another window: its nodes are there to decide from, and the same words are not said twice.
            assertEquals(json("""[{"id":"b","text":"다른 창","bounds":"0 10 10 20"}]"""), other["nodes"])
            assertFalse("changedText" in other)
            change(1, key)
            assertEquals(JsonPrimitive("gone"), click(other["snapshotId"], "b")["node"])
            assertEquals(listOf("a"), sent)
            // A control went away and its neighbour took over its id: no text shows it, so the answer has to.
            val times = Node("0.1","","곱하기",listOf("click"),"0 0 10 10","")
            val four = Node("0.2","","4",listOf("click"),"10 0 20 10","")
            change(1, Node("0.0","","지우기",listOf("click"),"0 20 10 30",""), times, four)
            val before = client.call("screen")["snapshotId"]
            change(1, times.copy(id = "0.0"), four.copy(id = "0.1"))
            val shifted = click(before, "0.1")
            assertEquals(JsonPrimitive(true), shifted["nodeIdsMoved"])
            assertFalse("changedText" in shifted)
            assertEquals(listOf("0.0", "0.1"), shifted.getValue("nodes").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content })
            assertEquals(JsonPrimitive("changed"), shifted["node"])
            // The same control with a new name is not a move.
            change(1, times.copy(id = "0.0", description = "나누기"), four.copy(id = "0.1"))
            val renamed = click(shifted["snapshotId"], "0.1")
            assertNull(renamed["nodeIdsMoved"])
            assertFalse("nodes" in renamed)
        } finally {
            grants.stop()
            server.stop()
        }
    }

    @Test fun readsAreMarkedReadOnlyAndWaitTheirTurnWhileActionsDoNot() {
        val reading = java.util.concurrent.Semaphore(0)
        val hold = java.util.concurrent.atomic.AtomicLong()
        var sent = 0
        val port = object : ScreenPort {
            override fun read(): Screen {
                reading.release()
                Thread.sleep(hold.get())
                return Screen("com.coredoit.fixture", 1, 1, listOf(Node("a","바다","",listOf("click"),"0 0 10 10","")), false)
            }
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome { sent++; return Outcome("sent") }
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
            val marked = client.rpc("tools/list","{}").getValue("tools").jsonArray.map { it.jsonObject }
                .filter { it["annotations"]?.jsonObject?.get("readOnlyHint") == JsonPrimitive(true) }
                .map { it.getValue("name").jsonPrimitive.content.removePrefix("android_") }
            assertEquals(setOf("screen","wait","find","status","list_apps"), marked.toSet())
            val id = client.call("screen")["snapshotId"]
            hold.set(400)
            reading.drainPermits()
            val answers = java.util.concurrent.ConcurrentLinkedQueue<JsonObject>()
            val readers = List(3) { Thread { answers.add(client.call("screen")) }.apply { start() } }
            assertTrue(reading.tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS))
            // Refused at once, never queued behind the reads.
            assertEquals(JsonPrimitive("busy"), client.call("click", """{"snapshotId":$id,"nodeId":"a"}""")["errorCode"])
            readers.forEach { it.join(10_000) }
            assertEquals(3, answers.count { "snapshotId" in it })
            assertEquals(0, sent)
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
            // What did not happen is not mentioned, and the ids a caller repeats are short.
            assertEquals(setOf("outcome", "snapshotId", "treeChanged", "changedText"), first.keys)
            assertTrue(Regex("[a-z][a-z2-9]{7}").matches(first.getValue("snapshotId").jsonPrimitive.content))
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

    /** Told "nothing changed" too early, a caller may press the same button again. */
    @Test fun aSlowAppIsGivenAMomentBeforeNothingChangedIsSaid() {
        var changeAt = Long.MAX_VALUE
        var delayMs = 200L
        val port = object : ScreenPort {
            fun late() = System.nanoTime() >= changeAt
            override fun read() = Screen("com.coredoit.fixture", 1, if (late()) 2 else 1, listOf(
                Node("a","전송","",listOf("click"),"0 0 10 10",""),
                Node("b",if (late()) "보냈습니다" else "대기","",emptyList(),"0 10 10 20","")), false)
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
                changeAt = if (delayMs < 0) Long.MAX_VALUE else System.nanoTime() + delayMs * 1_000_000L
                return Outcome("sent")
            }
            override fun awaitChange(revision: Long, timeoutMs: Long) = Thread.sleep(minOf(timeoutMs, 20L))
        }
        val client = LoopbackClient(testPort) { grants.token }
        val server = LocalMcpServer(ControlEngine(port, { grants.active }, { grants.control }, "com.coredoit.fixture"),
            com.coredoit.coredoit_android_use.session.ActivityLog())
        grants.start("com.coredoit.fixture", true)
        server.startOn(testPort, grants::authorize)
        try {
            client.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}""")
            client.rpc("notifications/initialized", "{}", 202)
            fun click(): JsonObject {
                changeAt = Long.MAX_VALUE
                return client.call("click", """{"snapshotId":${client.call("screen")["snapshotId"]},"nodeId":"a"}""")
            }
            assertEquals(listOf(JsonPrimitive("보냈습니다")), click().getValue("changedText").jsonArray)
            // A button that does nothing is reported as such, and soon.
            delayMs = -1
            val from = System.nanoTime()
            assertEquals(JsonPrimitive(false), click()["treeChanged"])
            assertTrue((System.nanoTime() - from) / 1_000_000 < 2000)
        } finally {
            grants.stop()
            server.stop()
        }
    }

    @Test fun onOffStatesAreReadableAndReportedAfterAClick() {
        var wifi = "on"
        var revision = 1L
        // The clickable row holds the words, its switch has no text of its own.
        val port = object : ScreenPort {
            override fun read() = Screen("com.coredoit.fixture", 1, revision, listOf(
                Node("0","","",listOf("click"),"0 0 100 20",""),
                Node("0.0","자동 표시","",emptyList(),"0 0 60 20",""),
                Node("0.1","","",emptyList(),"60 0 100 20","android:id/switch_widget",checked=wifi),
                Node("1","","",listOf("click"),"0 20 100 40","",checked="partial")), false)
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
                check(allowed())
                if (command.nodeId == "0") wifi = if (wifi == "on") "off" else "on"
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
            fun states(reply: JsonObject) = reply.getValue("nodes").jsonArray.map { it.jsonObject }
                .associate { it.getValue("id").jsonPrimitive.content to it["checked"]?.jsonPrimitive?.content }
            val all = mapOf("0" to null, "0.0" to null, "0.1" to "on", "1" to "partial")
            assertEquals(all, states(client.call("screen")))
            // A switch without words or actions of its own is not a layout-only node.
            val screen = client.call("screen", """{"format":"compact"}""")
            assertEquals(all, states(screen))
            val off = client.call("click", """{"snapshotId":${screen["snapshotId"]},"nodeId":"0"}""")
            assertEquals(JsonPrimitive(true), off["treeChanged"])
            assertFalse("changedText" in off)
            assertEquals(Json.parseToJsonElement("""[{"id":"0.1","checked":"off"}]"""), off["changedState"])
            assertEquals("off", states(client.call("screen"))["0.1"])
            // Nothing toggled: the field is absent instead of repeating current states.
            val same = client.call("click", """{"snapshotId":${client.call("screen")["snapshotId"]},"nodeId":"1"}""")
            assertEquals(JsonPrimitive("sent"), same["outcome"])
            assertEquals(JsonPrimitive(false), same["treeChanged"])
            assertFalse("changedState" in same)
        } finally {
            grants.stop()
            server.stop()
        }
    }

    @Test fun keyboardAndSlidingPagesReachTheReply() {
        var keyboard: String? = null
        var revision = 1L
        var moving = 0
        val port = object : ScreenPort {
            override fun read(): Screen {
                if (moving > 0) { moving--; throw Refused("obscured_window") }
                return Screen("com.coredoit.fixture", 1, revision, listOf(
                    Node("a","검색","",listOf("click","type"),"0 0 100 20","")), false, keyboard)
            }
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
                check(allowed())
                keyboard = "0 640 1920 1200"
                revision++
                moving = 3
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
            val before = client.call("screen")
            assertFalse("keyboard" in before)
            val up = client.call("click", """{"snapshotId":${before["snapshotId"]},"nodeId":"a"}""")
            // The page was still sliding for three reads; the reply waits instead of dropping the screen.
            assertTrue("snapshotId" in up)
            assertEquals(JsonPrimitive("0 640 1920 1200"), up["keyboard"])
            assertEquals(JsonPrimitive("0 640 1920 1200"), client.call("screen", """{"format":"compact"}""")["keyboard"])
            // A keyboard alone never makes an earlier reference stale.
            val id = client.call("screen")["snapshotId"]
            keyboard = null
            assertEquals(JsonPrimitive("sent"), client.call("click", """{"snapshotId":$id,"nodeId":"a"}""")["outcome"])
        } finally {
            grants.stop()
            server.stop()
        }
    }

    @Test fun navigationAndLaunchSayWhetherTheScreenCanBeRead() {
        val target = "com.coredoit.fixture"
        val sent = mutableListOf<String>()
        var page: (() -> Screen) = { Screen(target, 1, 1, listOf(Node("a","목록","",listOf("click"),"0 0 10 10","")), false) }
        val list = page
        val detail = { Screen(target, 2, 1, listOf(Node("a","상세","",listOf("click"),"0 0 10 10","")), false, "0 5 10 10") }
        val away: () -> Screen = { throw Refused("wrong_target") }
        var next = list
        val port = object : ScreenPort {
            override fun read() = page()
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean) = Outcome("sent")
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val commands = object : AppCommands {
            fun go(name: String): Outcome { sent.add(name); page = next; return Outcome("sent") }
            override fun open() = go("open")
            override fun back() = go("back")
            override fun home() = go("home")
        }
        val client = LoopbackClient(testPort) { grants.token }
        var live = true
        val server = LocalMcpServer(ControlEngine(port, { grants.active && live }, { grants.control }, target, commands = commands),
            com.coredoit.coredoit_android_use.session.ActivityLog())
        grants.start(target, true)
        server.startOn(testPort, grants::authorize)
        try {
            client.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}""")
            client.rpc("notifications/initialized", "{}", 202)
            fun json(text: String) = Json.parseToJsonElement(text)
            val open = """{"package":"$target"}"""
            next = detail
            val opened = client.call("open_app", open)
            assertEquals(json("""{"outcome":"sent","ready":true,"snapshotId":${opened["snapshotId"]},"keyboard":"0 5 10 10",
                "nodes":[{"id":"a","text":"상세","actions":["click"],"bounds":"0 0 10 10"}]}"""), opened)
            // The returned snapshot drives the next action without another screen read.
            next = list
            val back = client.call("back", """{"snapshotId":${opened["snapshotId"]}}""")
            assertEquals(json("""{"outcome":"sent","ready":true,"snapshotId":${back["snapshotId"]},"treeChanged":true,"windowChanged":true,
                "nodes":[{"id":"a","text":"목록","actions":["click"],"bounds":"0 0 10 10"}]}"""), back)
            next = away
            val left = json("""{"outcome":"sent","ready":false,"reason":"wrong_target"}""")
            assertEquals(left, client.call("home", """{"snapshotId":${back["snapshotId"]}}"""))
            page = list
            assertEquals(left, client.call("back", """{"snapshotId":${client.call("screen")["snapshotId"]}}"""))
            assertEquals(listOf("open", "back", "home", "back"), sent)
            // Not sent: no word about a screen.
            page = list
            assertEquals(json("""{"outcome":"not_sent","errorCode":"stale_snapshot"}"""),
                client.call("back", """{"snapshotId":${back["snapshotId"]}}"""))
            assertEquals(json("""{"outcome":"not_sent","errorCode":"blocked_app"}"""), client.call("open_app", """{"package":"other"}"""))
            // The permission ends during the wait: at once, without a screen, and still sent.
            next = { live = false; throw Refused("no_screen") }
            assertEquals(json("""{"outcome":"sent","ready":false,"reason":"cancelled"}"""), client.call("open_app", open))
            assertEquals(listOf("open", "back", "home", "back", "open"), sent)
        } finally {
            grants.stop()
            server.stop()
        }
    }

    /** Several clicks in one request exist only where no person approves single ones. */
    @Test fun aRowOfClicksIsOfferedInAutonomousModeAndSaysHowFarItGot() {
        val target = "com.coredoit.fixture"
        val keys = List(3) { Node("k$it", "$it", "", listOf("click"), "${it * 10} 0 ${it * 10 + 10} 10", "key") }
        var page = keys + Node("d", "", "", emptyList(), "0 20 90 30", "")
        var window = 1
        var live = true
        val pressed = mutableListOf<String>()
        var app: (Node) -> Outcome = { Outcome("sent") }
        val port = object : ScreenPort {
            override fun read() = Screen(target, window, pressed.size + 1L, page, false)
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
                val node = page.single { it.id == command.nodeId }
                pressed.add(node.text)
                page = keys + Node("d", pressed.joinToString(""), "", emptyList(), "0 20 90 30", "")
                return app(node)
            }
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val engine = ControlEngine(port, { true }, { true }, target)
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val item = unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe,
            com.coredoit.coredoit_android_use.session.AppCatalog.Target::class.java) as com.coredoit.coredoit_android_use.session.AppCatalog.Target
        fun features(vararg granted: com.coredoit.coredoit_android_use.advanced.Feature) = com.coredoit.coredoit_android_use.integration.LocalFeatures(
            com.coredoit.coredoit_android_use.advanced.Grant(setOf(target), granted.toSet(), 10), mapOf(target to item), target,
            { live }, { true }, clock = { 0L }, bind = { engine }, revoke = {})
        fun serve(local: com.coredoit.coredoit_android_use.integration.LocalFeatures, use: (LoopbackClient) -> Unit) {
            val client = LoopbackClient(testPort) { grants.token }
            val server = LocalMcpServer(engine, com.coredoit.coredoit_android_use.session.ActivityLog(), local = local)
            grants.start(target, true)
            server.startOn(testPort, grants::authorize)
            try {
                client.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}""")
                client.rpc("notifications/initialized", "{}", 202)
                use(client)
            } finally {
                grants.stop()
                server.stop()
            }
        }
        fun tools(client: LoopbackClient) = client.rpc("tools/list", "{}").getValue("tools").jsonArray.map { it.jsonObject }
            .associate { it.getValue("name").jsonPrimitive.content to it["inputSchema"] }
        serve(features()) { client -> assertFalse("android_click_sequence" in tools(client)) }
        serve(features(com.coredoit.coredoit_android_use.advanced.Feature.IMAGE)) { client ->
            assertEquals(Json.parseToJsonElement("""{"type":"object","properties":{"snapshotId":{"type":"string"},
                "nodeIds":{"type":"array","items":{"type":"string"},"minItems":1,"maxItems":20}},"required":["snapshotId","nodeIds"]}"""),
                tools(client)["android_click_sequence"])
            fun row(id: JsonElement?, ids: String) = client.call("click_sequence", """{"snapshotId":$id,"nodeIds":$ids}""")
            val first = client.call("screen", """{"format":"compact"}""")["snapshotId"]
            for (bad in listOf("[]", "\"k0\"", "[1]", "[\"k0\",\"\"]", List(21) { "\"k0\"" }.toString()))
                assertEquals(JsonPrimitive("invalid_arguments"), row(first, bad)["errorCode"])
            assertEquals(Json.parseToJsonElement("""{"outcome":"not_sent","errorCode":"invalid_node"}"""), row(first, """["k0","x"]"""))
            assertEquals(emptyList<String>(), pressed)
            // The refused lists did not use up the screen.
            val done = row(first, """["k1","k1","k2","k0"]""")
            assertEquals(Json.parseToJsonElement("""{"outcome":"sent","clicked":4,"snapshotId":${done["snapshotId"]},
                "treeChanged":true,"changedText":["1120"]}"""), done)
            // A spent screen gives no new id to repeat the row with.
            assertEquals(Json.parseToJsonElement("""{"outcome":"not_sent","errorCode":"stale_snapshot"}"""), row(first, """["k1","k1"]"""))
            assertEquals(4, pressed.size)
            // A dialog in the middle: the rest is not sent, and the screen to go on from is there.
            app = { if (pressed.size == 6) { window = 2; page = listOf(Node("ok", "확인", "", listOf("click"), "0 0 9 9", "")) }; Outcome("sent") }
            val some = row(done["snapshotId"], """["k0","k0","k0"]""")
            assertEquals(Json.parseToJsonElement("""{"outcome":"partial","clicked":2,"stopped":"window_changed","snapshotId":${some["snapshotId"]},
                "treeChanged":true,"windowChanged":true,"nodes":[{"id":"ok","text":"확인","actions":["click"],"bounds":"0 0 9 9"}]}"""), some)
            assertEquals(6, pressed.size)
            window = 1; page = keys
            app = { Outcome("unknown", "delivery_uncertain") }
            val unknown = row(client.call("screen")["snapshotId"], """["k0","k1"]""")
            assertEquals(JsonPrimitive("unknown"), unknown["outcome"])
            assertEquals(7, pressed.size)
            // The session ended on the way: what was sent stays sent, and the screen stays private.
            app = { live = false; Outcome("sent") }
            assertEquals(Json.parseToJsonElement("""{"outcome":"sent","clicked":1}"""),
                row(client.call("screen")["snapshotId"], """["k0"]"""))
        }
    }

    @Test fun aSessionThatEndsDuringTheWaitKeepsTheCommandSentAndTheScreenPrivate() {
        val target = "com.coredoit.fixture"
        var live = true
        var opens = 0
        var delivery: () -> Outcome = { live = false; Outcome("sent") }
        val port = object : ScreenPort {
            override fun read() = Screen(target, 1, 1, listOf(Node("a","비공개","",listOf("click"),"0 0 10 10","")), false)
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean) = delivery()
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val commands = object : AppCommands {
            override fun open() = if (live) { opens++; live = false; Outcome("sent") } else Outcome("not_sent", "cancelled")
            override fun back() = Outcome("sent")
            override fun home() = Outcome("sent")
        }
        // The engine alone would still read here, so only the session check after the call can refuse.
        val engine = ControlEngine(port, { true }, { true }, target, commands = commands)
        // An Android value the session only passes on; its constructor needs a device.
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val app = unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe,
            com.coredoit.coredoit_android_use.session.AppCatalog.Target::class.java) as com.coredoit.coredoit_android_use.session.AppCatalog.Target
        val local = com.coredoit.coredoit_android_use.integration.LocalFeatures(
            com.coredoit.coredoit_android_use.advanced.Grant(setOf(target), emptySet(), 10), mapOf(target to app), target,
            { live }, { true }, bind = { engine }, revoke = {})
        val client = LoopbackClient(testPort) { grants.token }
        val server = LocalMcpServer(engine, com.coredoit.coredoit_android_use.session.ActivityLog(), local = local)
        grants.start(target, true)
        server.startOn(testPort, grants::authorize)
        try {
            client.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}""")
            client.rpc("notifications/initialized", "{}", 202)
            val open = """{"package":"$target"}"""
            assertEquals(Json.parseToJsonElement("""{"outcome":"sent","ready":false,"reason":"cancelled"}"""), client.call("open_app", open))
            assertEquals(Json.parseToJsonElement("""{"outcome":"not_sent","errorCode":"cancelled"}"""), client.call("open_app", open))
            assertEquals(1, opens)
            // The same for a click: it was sent, so it is never reported as not sent.
            live = true
            val screen = client.call("screen")
            assertEquals(Json.parseToJsonElement("""{"outcome":"sent"}"""),
                client.call("click", """{"snapshotId":${screen["snapshotId"]},"nodeId":"a"}"""))
            // Not knowing whether it arrived is never told as "not sent", with or without the session.
            for (ends in listOf(false, true)) {
                live = true
                delivery = { live = !ends; error("lost") }
                assertEquals(Json.parseToJsonElement("""{"outcome":"unknown","errorCode":"delivery_failed"}"""),
                    client.call("click", """{"snapshotId":${client.call("screen")["snapshotId"]},"nodeId":"a"}"""))
            }
            // A command waits for a running read only as long as it is told to; a read never waits here.
            live = true
            val held = java.util.concurrent.CountDownLatch(1)
            val holding = java.util.concurrent.CountDownLatch(1)
            val reader = kotlin.concurrent.thread { local.serial { holding.countDown(); held.await() } }
            holding.await()
            assertEquals("busy", assertThrows(Refused::class.java) { local.serial { fail() } }.code)
            var asked = 0
            assertEquals("busy", assertThrows(Refused::class.java) { local.serial({ ++asked < 3 }) { fail() } }.code)
            assertEquals(3, asked)
            assertEquals("done", local.serial({ held.countDown(); true }) { "done" })
            reader.join()
        } finally {
            grants.stop()
            server.stop()
        }
    }

    @Test fun launchThatNeedsApprovalSaysNothingAboutTheScreen() {
        val gate = com.coredoit.coredoit_android_use.engine.ActionConsent({ 0L }) { "owner" }
        gate.enable(true)
        val port = object : ScreenPort {
            override fun read() = Screen("com.coredoit.fixture", 1, 1, emptyList(), false)
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean) = Outcome("sent")
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val client = LoopbackClient(testPort) { grants.token }
        val server = LocalMcpServer(ControlEngine(port, { grants.active }, { false }, "com.coredoit.fixture", consent = gate,
            approvedLaunch = { error("not approved") }), com.coredoit.coredoit_android_use.session.ActivityLog())
        grants.start("com.coredoit.fixture", true)
        server.startOn(testPort, grants::authorize)
        try {
            client.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}""")
            client.rpc("notifications/initialized", "{}", 202)
            assertEquals(Json.parseToJsonElement("""{"outcome":"pending_approval"}"""),
                client.call("open_app", """{"package":"com.coredoit.fixture"}"""))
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
