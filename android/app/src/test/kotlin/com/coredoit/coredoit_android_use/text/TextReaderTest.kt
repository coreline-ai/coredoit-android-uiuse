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
