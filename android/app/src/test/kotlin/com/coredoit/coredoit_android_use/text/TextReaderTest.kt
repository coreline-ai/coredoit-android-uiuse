package com.coredoit.coredoit_android_use.text

import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class TextReaderTest {
    private var raw = "가"
    private var partial = false
    private var extra = 0
    private val port = object : ScreenPort {
        override fun read() = Screen("doc", 9, 1, listOf(
            Node("n",raw.take(256),raw.take(256),emptyList(),"0 0 10 10","",raw.length > 256),
            Node("m","outside","",emptyList(),"0 10 10 20",""),
            Node("hidden","secret","",emptyList(),"0 30 10 40","",obscured=true)) + List(extra) { Node("a$it","row$it","",emptyList(),"0 0 5 5","") }, partial)
        override fun original(expected: Screen, id: String) = raw
        override fun perform(expected: Screen, command: Command, allowed: () -> Boolean) = error("must not write")
        override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
    }
    private val engine = ControlEngine(port,{true},{false},"doc")
    private val reader = TextReader()
    private fun observe(since: String? = null) = reader.observe(engine, buildJsonObject {
        put("region","0 0 10 10")
        if (since != null) { put("mode","delta"); put("since", since) }
    })

    @Test fun tooManyRowsAndIntersectingRegionAreIncomplete() {
        assertEquals(JsonPrimitive(raw),observe()["text"])
        val crossing = reader.observe(engine,buildJsonObject { put("region","2 0 8 10") })
        assertEquals(JsonPrimitive(""),crossing["text"])
        assertEquals(JsonPrimitive(true),crossing["truncated"])
        extra = 300
        val frame = observe()
        assertEquals(JsonPrimitive(true),frame["truncated"])
        assertFalse(frame.getValue("text").jsonPrimitive.content.contains("row253"))
    }

    @Test fun aNodeWithoutAnySizeIsJustNotInTheRegion() {
        val flat = ControlEngine(object : ScreenPort by port {
            override fun read() = port.read().let { it.copy(nodes = it.nodes + Node("flat","선","",emptyList(),"0 5 10 5","")) }
        },{true},{false},"doc")
        val seen = TextReader().observe(flat, buildJsonObject { put("region","0 0 10 10") })
        assertEquals(JsonPrimitive(raw), seen["text"])
        assertEquals(JsonPrimitive(false), seen["truncated"])
        assertNull(Box.of(Node("a","","",emptyList(),"4 4 4 9","")))
        assertEquals(Box(0,5,10,6), Box.of(Node("a","","",emptyList(),"0 5 10 6","")))
    }

    @Test fun regionAndDelta() {
        val first = observe()
        assertEquals(JsonPrimitive(raw),first["text"])
        val second = observe(first.getValue("snapshotId").jsonPrimitive.content)
        assertEquals(0,second.getValue("items").jsonArray.size)
        raw = "new"
        val third = observe(second.getValue("snapshotId").jsonPrimitive.content)
        assertTrue(third.toString().contains("new"))
        assertFalse(third.toString().contains("outside"))
        partial = true
        assertEquals(JsonPrimitive(true),observe()["truncated"])
        assertThrows(Refused::class.java) { observe("invalid") }
        assertFalse(reader.observe(engine,buildJsonObject {}).toString().contains("secret"))
    }

    @Test fun aDeltaWithoutABaselineLeavesTheSnapshotUsable() {
        val id = engine.screen().snapshotId
        assertEquals("baseline_required", assertThrows(Refused::class.java) { observe(id) }.code)
        assertEquals(raw, engine.original(id, "n"))
        // The same holds when the region differs from the one that was compared before.
        val first = observe().getValue("snapshotId").jsonPrimitive.content
        assertEquals("baseline_required", assertThrows(Refused::class.java) {
            reader.observe(engine, buildJsonObject { put("mode","delta"); put("since",first) })
        }.code)
        assertEquals(raw, engine.original(first, "n"))
    }

    @Test fun onOffStatesReachUiCompactAndDelta() {
        var state = "off"
        val engine = ControlEngine(object : ScreenPort {
            override fun read() = Screen("doc", 9, 1, listOf(
                Node("t","알림","",emptyList(),"0 0 10 10",""),
                Node("s","","",emptyList(),"10 0 20 10","",checked=state)), false)
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean) = error("must not write")
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        },{true},{false},"doc")
        fun items(args: JsonObjectBuilder.() -> Unit) = reader.observe(engine,buildJsonObject(args))
        fun parsed(text: String) = Json.parseToJsonElement(text)
        assertEquals(JsonPrimitive("알림"),items {}["text"])
        assertEquals(parsed("""[["t","알림"],["s","","off"]]"""),items { put("format","compact") }["items"])
        val ui = items { put("mode","ui") }
        assertEquals(parsed("""[{"id":"t","bounds":"0 0 10 10","text":"알림"},
            {"id":"s","bounds":"10 0 20 10","checked":"off"}]"""),ui["items"])
        state = "on"
        val delta = items { put("mode","delta"); put("since",ui.getValue("snapshotId").jsonPrimitive.content) }
        assertEquals(parsed("""[{"id":"s","bounds":"10 0 20 10","checked":"on"}]"""),delta["items"])
    }

    @Test fun pagedUnicodeIsLossless() {
        for (size in listOf(255,256,257,20000)) {
            raw = "가".repeat(size)
            assertEquals(JsonPrimitive(size>256),observe()["truncated"])
        }
        raw = "가".repeat(255) + "😀" + "abc".repeat(300)
        val id = observe().getValue("snapshotId")
        var cursor: JsonElement? = null
        fun next() = reader.read(engine,buildJsonObject {
            put("snapshotId",id); put("nodeId","n"); put("limit",256)
            cursor?.let { put("cursor",it) }
        })
        val full = StringBuilder()
        do {
            val row = next()
            val chunk = row.getValue("text").jsonPrimitive.content
            assertFalse(chunk.last().isHighSurrogate())
            full.append(chunk)
            cursor = row["cursor"]
        } while (cursor != null)
        assertEquals(raw,full.toString())
        cursor = next()["cursor"]
        raw += "!"
        assertThrows(Refused::class.java) { next() }
    }
}
