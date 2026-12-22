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
    // Unrelated accessibility events: they advance the revision without changing any row.
    private var background = 0L
    private var bumpOnRead = -1
    private var readsSinceMove = 0
    // A scroll animates: this many reads after each move overlap accessibility events.
    private var tornPerMove = 0
    private var torn = 0
    private var last = 987
    // A collapsing app bar: the list grows upward once it leaves the top, shrinks back at the top.
    private var collapse = false
    private var top = 10
    // The platform drops the scroll action for a direction the list cannot move in.
    private var edges = false
    // Rows as containers whose description is stale (reused without an update) over their text.
    private var ghost = false
    private val dataset = List(1000) { if (it in 3..5) "repeat" else "row-$it" }
    private val port = object : ScreenPort {
        override fun read(): Screen {
            if (torn > 0) { torn--; throw Refused("stale_snapshot") }
            return Screen("app", 1, revision(), listOf(
                Node("0",title,"", emptyList(),"0 0 90 $top",""),
                Node("1","","",listOf("scroll"),"0 $top 100 140","list")
            ) + dataset.drop(offset).take(13).flatMapIndexed { i,text ->
                val bounds = "0 ${top+i*10} 100 ${top+10+i*10}"
                if (!ghost) listOf(Node("1.$i",text,"",emptyList(),bounds,"item"))
                else listOf(Node("1.$i","","stale-${(offset+i*7)%5}",listOf("click"),bounds,"row"),
                            Node("1.$i.0",text,"",emptyList(),bounds,"item"))
            },false)
        }
        override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
            check(expected == read() && allowed() && command.action == "scroll")
            if (edges && (if (command.value == "forward") offset == last else offset == 0))
                throw Refused("unsupported_action")
            moves++
            readsSinceMove = 0
            offset = (offset + if (command.value == "forward") step else -step).coerceIn(0,last)
            torn = tornPerMove
            if (collapse) top = if (offset == 0) 10 else 5
            return Outcome("sent")
        }
        override fun awaitChange(revision: Long, timeoutMs: Long) {
            now += timeoutMs
            callback()
        }
    }
    private fun revision(): Long {
        if (++readsSinceMove == bumpOnRead) background++
        return moves.toLong() + background * 1000
    }
    private val engine = ControlEngine(port,{live},{true},"app")
    private val collector = ScrollCollector { now }
    private fun start(dir: String = "forward", limit: Int = 10, stop: Boolean = true) = collector.start(engine, buildJsonObject {
        put("snapshotId",engine.screen().snapshotId)
        put("nodeId","1"); put("direction",dir); put("maxScrolls",limit)
        if (stop) put("stopText",if (dir == "forward") "row-999" else "row-0")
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

    @Test fun unrelatedEventsReanchorWithoutExtraScrolls() {
        // Between collect_text and collect_next the AI thinks; the screen revision moves on.
        val first = start(limit = 2)
        background++
        // After each settled page, the read that would dispatch the next scroll sees a newer revision.
        bumpOnRead = 3
        val page = next(first)
        assertEquals(JsonPrimitive("scroll_limit"), page["stopReason"])
        assertEquals(2, moves)
        assertEquals(18, data(page).size)
        // Stopping the live collection works, stopping it again is not an error.
        assertEquals(JsonPrimitive("cancelled"), collector.stop(engine, page)["outcome"])
        assertEquals(JsonPrimitive("not_active"), collector.stop(engine, page)["outcome"])
    }

    @Test fun tornReadsWhileTheListSettlesAreWaitedOutNotReported() {
        // More torn reads per scroll than one bounded engine re-read covers.
        tornPerMove = 6
        val page = next(start(limit = 2))
        assertEquals(JsonPrimitive("scroll_limit"), page["stopReason"])
        assertEquals(2, moves)
        assertEquals(dataset.subList(13, 31), data(page))
    }

    @Test fun theEndOfTheListIsReportedWithoutRepeatingRows() {
        // Last page: the list moves one more row and nothing new appears below it.
        offset = 987
        last = 988
        val end = next(start(stop = false))
        assertEquals(JsonPrimitive("end"), end["stopReason"])
        assertEquals(1, moves)
        assertEquals(emptyList<String>(), data(end))
        assertEquals(JsonPrimitive(12), end["overlapRemoved"])
        assertEquals(JsonPrimitive(false), end["hasMore"])
        assertEquals(JsonPrimitive(false), end["truncated"])
        assertFalse("cursor" in end)
        fun rows(vararg pairs: Pair<String, Int>) = pairs.mapIndexed { i, (value, top) ->
            Node("0.$i",value,"",emptyList(),"0 $top 10 ${top+1}","item")
        }
        val page = rows("a" to 0, "b" to 1, "c" to 2)
        assertTrue(OverlapMatcher.exhausted(page, rows("b" to 0, "c" to 1), false))
        assertTrue(OverlapMatcher.exhausted(page, rows("a" to 1, "b" to 2), true))
        // A pinned list (no movement) or a new row is not an end.
        assertFalse(OverlapMatcher.exhausted(page, rows("b" to 1, "c" to 2), false))
        assertFalse(OverlapMatcher.exhausted(page, rows("b" to 0, "c" to 1, "d" to 2), false))
        assertFalse(OverlapMatcher.exhausted(page, rows("b" to 0, "c" to 1), true))
    }

    @Test fun collapsingAppBarMovesTheListWithoutEndingTheCollection() {
        collapse = true
        edges = true
        val down = next(start(limit = 2, stop = false))
        assertEquals(JsonPrimitive("scroll_limit"), down["stopReason"])
        assertEquals(dataset.subList(13, 31), data(down))
        assertEquals(5, top)
        collector.stop(engine, down)
        val first = start(dir = "backward", limit = 3, stop = false)
        val up = next(first)
        // Two scrolls back to the top (the bar expands again), then the platform offers no further scroll.
        assertEquals(JsonPrimitive("end"), up["stopReason"])
        assertEquals(JsonPrimitive(false), up["hasMore"])
        assertEquals(dataset.subList(0, 31), data(up) + data(first))
        assertEquals(10, top)
        assertEquals(4, moves)
    }

    @Test fun aChangeAfterSomePagesReturnsThosePages() {
        var ticks = 0
        // Two reads settle the first page; the second scroll then finds a different screen.
        callback = { if (++ticks == 3) title = "B" }
        val page = next(start(limit = 3))
        assertEquals(JsonPrimitive("context_changed"), page["stopReason"])
        assertEquals(dataset.subList(13, 22), data(page))
        assertEquals(2, moves)
        assertEquals(JsonPrimitive("context_changed"), page["gaps"]!!.jsonArray.single())
    }

    @Test fun workLimitsAboveTheMaximumAreLowered() {
        assertEquals(10, buildJsonObject { put("maxScrolls", 20) }.number("maxScrolls", 10, 3))
        assertEquals(3, buildJsonObject { }.number("maxScrolls", 10, 3))
        assertEquals(7, buildJsonObject { put("maxScrolls", 7) }.number("maxScrolls", 10, 3))
        for (bad in listOf(JsonPrimitive(0), JsonPrimitive(-1), JsonPrimitive("5"), JsonPrimitive(2.5)))
            assertEquals("invalid_arguments", assertThrows(Refused::class.java) {
                buildJsonObject { put("maxScrolls", bad) }.number("maxScrolls", 10, 3)
            }.code)
        // A collection asked for more scrolls than one batch allows still starts, capped at 10.
        val page = collector.start(engine, buildJsonObject {
            put("snapshotId", engine.screen().snapshotId); put("nodeId", "1"); put("direction", "forward"); put("maxScrolls", 20)
        })
        assertEquals(JsonPrimitive("ready"), page["stopReason"])
        val batch = next(page)
        assertEquals(JsonPrimitive(10), batch["scrollCount"])
        assertEquals(10, moves)
    }

    @Test fun rowsCutByTheListEdgeStillShowContinuity() {
        fun row(id: Int, value: String, t: Int, b: Int) = Node("0.$id",value,"",emptyList(),"0 $t 10 $b","item")
        val list = Box(0, 100, 10, 200)
        // After a 60px scroll, b is cut by the top edge and reports only its visible part.
        val before = listOf(row(0,"a",120,140), row(1,"b",150,170), row(2,"c",180,200))
        val after = listOf(row(0,"b",100,110), row(1,"c",120,140), row(2,"d",150,170))
        assertEquals(0, OverlapMatcher.overlap(before, after, false))
        assertEquals(2, OverlapMatcher.overlap(before, after, false, list to list))
        // The same cut rows moving by different amounts are still not continuous.
        val skewed = listOf(row(0,"b",100,110), row(1,"c",125,145), row(2,"d",150,170))
        assertEquals(0, OverlapMatcher.overlap(before, skewed, false, list to list))
    }

    @Test fun staleContainerDescriptionsAreNotCollectedAsText() {
        ghost = true
        var page = start()
        val items = data(page).toMutableList()
        while ("cursor" in page) {
            page = next(page)
            items.addAll(data(page))
        }
        assertEquals(JsonPrimitive("matched"), page["stopReason"])
        assertEquals(dataset, items)
    }

    @Test fun changedRowsAfterAnEventStopInsteadOfScrolling() {
        val first = start(limit = 2)
        background++
        offset += 1
        assertEquals("context_changed", assertThrows(Refused::class.java) { next(first) }.code)
        assertEquals(0, moves)
        assertEquals(JsonPrimitive("not_active"), collector.stop(engine, first)["outcome"])
    }

    @Test fun cancellationStopsInFlightBatch() {
        val first = start()
        callback = { collector.stop(engine, first); callback = {} }
        assertThrows(Refused::class.java) { next(first) }
        assertEquals(1,moves)
    }

    @Test fun contextChangeAndRevocationStopImmediately() {
        callback = { title = "B" }
        // The scroll already happened: report the change as a partial result, not an error.
        val changed = next(start())
        assertEquals(JsonPrimitive("context_changed"), changed["stopReason"])
        assertEquals(JsonNull, changed["hasMore"])
        assertEquals(emptyList<String>(), data(changed))
        assertFalse("cursor" in changed)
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
