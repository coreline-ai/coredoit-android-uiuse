package com.coredoit.coredoit_android_use.text

import com.coredoit.coredoit_android_use.collection.*
import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ScrollCollectorTest {
    private var now = 0L
    private var offset = 0
    private var step = 9
    private var moves = 0
    private var title = "A"
    private var live = true
    private var callback: () -> Unit = {}
    private val dataset = List(1000) { if (it in 3..5) "repeat" else "row-$it" }
    private val port = object : ScreenPort {
        override fun read() = Screen("app", 1, moves.toLong(), listOf(
            Node("0",title,"", emptyList(),"0 0 90 10",""),
            Node("1","","",listOf("scroll"),"0 10 100 140","list")
        ) + dataset.drop(offset).take(13).mapIndexed { i,text ->
            Node("1.$i",text,"",emptyList(),"0 ${10+i*10} 100 ${20+i*10}","item")
        },false)
        override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
            check(expected == read() && allowed() && command.action == "scroll")
            moves++
            offset = (offset + if (command.value == "forward") step else -step).coerceIn(0,987)
            return Outcome("sent")
        }
        override fun awaitChange(revision: Long, timeoutMs: Long) {
            now += timeoutMs
            callback()
        }
    }
    private val engine = ControlEngine(port,{live},{true},"app")
    private val collector = ScrollCollector { now }
    private fun start(dir: String = "forward", limit: Int = 10) = collector.start(engine, buildJsonObject {
        put("snapshotId",engine.screen().snapshotId)
        put("nodeId","1"); put("direction",dir); put("maxScrolls",limit)
        put("stopText",if (dir == "forward") "row-999" else "row-0")
    })
    private fun next(page: JsonObject) = collector.next(engine,page) { live }
    private fun data(page: JsonObject) = page.getValue("items").jsonArray.map { it.jsonPrimitive.content }

    @Test fun thousandRowsInBothDirectionsPreserveIdenticalMessages() {
        for (direction in listOf("forward","backward")) {
            var page = start(direction)
            val items = data(page).toMutableList()
            var batches = 0
            while ("cursor" in page) {
                assertTrue(++batches <= 11)
                page = next(page)
                items.addAll(if (direction=="forward") items.size else 0,data(page))
            }
            assertEquals(JsonPrimitive("matched"),page["stopReason"])
            assertEquals(dataset,items)
        }
    }

    @Test fun delayedRowsWithoutNotificationAndChangingListStayBounded() {
        var ticks = 0
        callback = {
            // A second layout moves an item before stability. No new revision is signalled.
            if (++ticks == 1) offset -= 1
            if (ticks == 2) offset += 1
        }
        val batch = next(start(limit=2))
        assertEquals(2,moves)
        assertEquals(dataset.subList(13,31),data(batch))
        assertEquals(JsonPrimitive("scroll_limit"),batch["stopReason"])
        assertTrue(ticks >= 5)
    }

    @Test fun noRetryAfterScrollingOrTimeout() {
        val first = start(limit=1)
        val second = next(first)
        assertThrows(Refused::class.java) { next(first) }
        assertEquals(1,moves)
        step = 0
        assertEquals(JsonPrimitive("no_stable_progress"),next(second)["stopReason"])
        assertEquals(2,moves)
        val stale = start()
        now += 60000
        assertThrows(Refused::class.java) { next(stale) }
        assertEquals(2,moves)
    }

    @Test fun uncertainOverlapReturnsDataNotFalseSuccess() {
        step = 20
        val last = next(start())
        assertEquals(JsonPrimitive("uncertain_overlap"),last["stopReason"])
        assertEquals(13,data(last).size)
        assertEquals(JsonNull,last["hasMore"])
        assertEquals(1,moves)
        fun rows(vararg values: String) = values.mapIndexed { i, value ->
            Node("0.$i",value,"",emptyList(),"0 $i 10 ${i+1}","item")
        }
        assertEquals(0,OverlapMatcher.overlap(rows("a","x","x"),rows("x","x","b"),false))
        val shifted = rows("x","y","b").toMutableList()
        shifted[1] = shifted[1].copy(bounds = "0 2 10 3")
        assertEquals(0,OverlapMatcher.overlap(rows("a","x","y"),shifted,false))
    }

    @Test fun cancellationStopsInFlightBatch() {
        val first = start()
        callback = { collector.stop(engine, first); callback = {} }
        assertThrows(Refused::class.java) { next(first) }
        assertEquals(1,moves)
    }

    @Test fun contextChangeAndRevocationStopImmediately() {
        callback = { title = "B" }
        assertThrows(Refused::class.java) { next(start()) }
        callback = { live = false }
        assertThrows(Refused::class.java) { next(start()) }
        assertEquals(2,moves)
    }

    @Test fun standbyScrollPermissionDoesNotGrantOtherActions() {
        val scoped = ControlEngine(port,{live},{false},"app",scrollOnly=true)
        for (action in listOf("click","type","swipe","long_click")) {
            assertEquals("read_only",scoped.execute(Command(action,scoped.screen().snapshotId,"1")).errorCode)
        }
        assertFalse(scoped.canRequestActions())
        assertEquals("sent",scoped.execute(Command("scroll",scoped.screen().snapshotId,"1","forward")).outcome)
        assertEquals(1,moves)
        live=false
        assertFalse(scoped.canBrowse())
    }

    @Test fun readOnlyBlockedWithoutMoving() {
        val reader = ControlEngine(port,{true},{false},"app")
        assertEquals("read_only",assertThrows(Refused::class.java) {
            collector.start(reader,buildJsonObject {})
        }.code)
        assertEquals(0,moves)
    }
}
