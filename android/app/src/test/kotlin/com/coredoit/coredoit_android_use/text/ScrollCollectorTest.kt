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
    // What a read answers instead of the list, and for how many reads: a notification over it, or another app.
    private var refusal = ""
    private var refusals = 0
    private var last = 987
    // A collapsing app bar: the list grows upward once it leaves the top, shrinks back at the top.
    private var collapse = false
    private var top = 10
    // The platform drops the scroll action for a direction the list cannot move in.
    private var edges = false
    // Rows as containers whose description is stale (reused without an update) over their text.
    private var ghost = false
    // Rows one short swipe moves; 0 means the list offers no swipe.
    private var swipe = 0
    private var swipes = 0
    // Arriving at the top first stops a few pixels short of it, as a page scroll can.
    private var short = 0
    private var shift = 0
    // Rows that fit; a keyboard over the list leaves fewer, and it closes on the first move or swipe.
    private var fit = 13
    private var closesOn = ""
    private var keyboard: String? = null
    private var behind = emptyList<String>()
    private val dataset = List(1000) { if (it in 3..5) "repeat" else "row-$it" }
    private val port = object : ScreenPort {
        override fun read(): Screen {
            if (torn > 0) { torn--; throw Refused("stale_snapshot") }
            if (refusals > 0) { refusals--; throw Refused(refusal) }
            return Screen("app", 1, revision(), listOf(
                Node("0",title,"", emptyList(),"0 0 90 $top",""),
                Node("1","","",if (swipe > 0) listOf("scroll","swipe") else listOf("scroll"),"0 $top 100 140","list")
            ) + dataset.drop(offset).take(fit).flatMapIndexed { i,text ->
                val bounds = "0 ${maxOf(top,top+i*10-shift)} 100 ${top+10+i*10-shift}"
                if (!ghost) listOf(Node("1.$i",text,"",emptyList(),bounds,"item"))
                else listOf(Node("1.$i","","stale-${(offset+i*7)%5}",listOf("click"),bounds,"row"),
                            Node("1.$i.0",text,"",emptyList(),bounds,"item"))
            },false,keyboard,behind)
        }
        override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
            check(expected == read() && allowed())
            if (command.action == closesOn) fit = 13
            if (command.action == "swipe") {
                swipes++
                readsSinceMove = 0
                background++
                // Finger up shows later rows, finger down earlier ones.
                offset = (offset + if (command.value == "up") swipe else -swipe).coerceIn(0,last)
                return Outcome("sent")
            }
            check(command.action == "scroll")
            if (edges && (if (command.value == "forward") offset == last else offset == 0 && shift == 0))
                throw Refused("unsupported_action")
            moves++
            readsSinceMove = 0
            offset = (offset + if (command.value == "forward") step else -step).coerceIn(0,last)
            shift = if (offset == 0) short else 0
            if (offset == 0) short = 0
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
    private var held = false
    private val engine = ControlEngine(port,{live},{true},"app",held = { held })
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

    @Test fun aGapWhileAKeyboardCoversTheListNamesTheKeyboard() {
        // The list scrolls by its whole height, but only the rows above the keyboard show.
        fit = 4
        keyboard = "0 50 100 140"
        val first = start()
        assertNull(first["keyboard"])
        val gap = next(first)
        assertEquals(JsonPrimitive("uncertain_overlap"), gap["stopReason"])
        assertEquals(JsonPrimitive(keyboard), gap["keyboard"])
        keyboard = null
        offset = 0
        assertNull(next(start())["keyboard"])
    }

    @Test fun rowsLeftBehindTheKeyboardAreNotTheEndOfTheList() {
        keyboard = "0 140 100 200"
        behind = listOf("1")
        // Either the platform offers no further scroll, or the last page repeats the one before it.
        for ((known, end) in listOf(true to 987, false to 988)) {
            edges = known
            offset = 987
            last = end
            val page = next(start(stop = false))
            assertEquals(JsonPrimitive("behind_keyboard"), page["stopReason"])
            assertEquals(JsonPrimitive(true), page["truncated"])
            assertEquals(JsonPrimitive(keyboard), page["keyboard"])
        }
        // Going up, what is behind the keyboard was never part of the request.
        edges = true
        offset = 0
        val top = next(start("backward", stop = false))
        assertEquals(JsonPrimitive("end"), top["stopReason"])
        assertNull(top["keyboard"])
    }

    @Test fun aPageThatSharesOneRowIsJoinedThroughAShortSwipeBack() {
        // Page scrolls move 12 of 13 rows (one common row), or 15 (two rows skipped).
        for (pageStep in listOf(12, 15)) for (direction in listOf("forward","backward")) {
            step = pageStep
            swipe = 6
            swipes = 0
            offset = if (direction == "forward") 0 else last
            var page = start(direction)
            val items = data(page).toMutableList()
            var batches = 0
            while ("cursor" in page) {
                assertTrue(++batches <= 30)
                page = next(page)
                items.addAll(if (direction == "forward") items.size else 0, data(page))
            }
            assertEquals("$pageStep $direction", JsonPrimitive("matched"), page["stopReason"])
            assertEquals(dataset, items)
            assertTrue(swipes > 0)
        }
    }

    @Test fun aLongSlowListContinuesAcrossCallsInsteadOfTimingOut() {
        // 0.5s of extra delay per wait: far more pages than one 6-second call can read.
        callback = { now += 500 }
        for (pageStep in listOf(9, 12)) for (direction in listOf("forward","backward")) {
            step = pageStep
            swipe = if (pageStep == 12) 6 else 0
            offset = if (direction == "forward") 0 else last
            var page = start(direction)
            val items = data(page).toMutableList()
            val reasons = mutableSetOf<String>()
            while ("cursor" in page) {
                val began = now
                page = next(page)
                assertTrue(now - began <= 6000)
                assertTrue(page.getValue("stopReason").jsonPrimitive.content != "time_limit" || data(page).isNotEmpty())
                reasons += page.getValue("stopReason").jsonPrimitive.content
                items.addAll(if (direction == "forward") items.size else 0, data(page))
            }
            assertEquals("$pageStep $direction", setOf("time_limit","matched"), reasons)
            assertEquals(dataset, items)
        }
    }

    @Test fun aPageWithoutTimeForItsBridgeIsKeptForTheNextCall() {
        step = 12
        swipe = 6
        callback = { now += 500 }
        val first = collector.start(engine, buildJsonObject {
            put("snapshotId",engine.screen().snapshotId); put("nodeId","1"); put("direction","forward")
            put("maxScrolls",1); put("timeoutMs",2500)
        })
        val held = next(first)
        assertEquals(JsonPrimitive("time_limit"), held["stopReason"])
        assertEquals(emptyList<String>(), data(held))
        assertEquals(0, swipes)
        // The next call confirms that page first, without scrolling past it.
        val page = next(held)
        assertEquals(1, swipes)
        assertEquals(1, moves)
        assertEquals(dataset.subList(13, 25), data(page))
        assertTrue("cursor" in page)
    }

    @Test fun stoppingAFewPixelsShortOfTheTopIsNotANewPage() {
        edges = true
        swipe = 6
        // Reached through a bridge (one common row), or directly (four common rows).
        for (pageStep in listOf(12, 9)) {
            step = pageStep
            offset = pageStep
            short = 4
            swipes = 0
            val first = start("backward", stop = false)
            val page = next(first)
            assertEquals("$pageStep", JsonPrimitive("end"), page["stopReason"])
            assertEquals(dataset.subList(0, pageStep + 13), data(page) + data(first))
            assertEquals(1, swipes)
            assertEquals(0, shift)
        }
    }

    @Test fun aPageThatDoesNotShowInTimeIsLookedForOnceMoreThenEndsWithTimeout() {
        callback = { now += 7000 }
        val held = next(start())
        assertEquals(JsonPrimitive("time_limit"), held["stopReason"])
        assertEquals(emptyList<String>(), data(held))
        val page = next(held)
        assertEquals(JsonPrimitive("timeout"), page["stopReason"])
        assertEquals(JsonNull, page["hasMore"])
        assertFalse("cursor" in page)
        assertEquals(1, moves)
    }

    @Test fun aPageThatShowsAfterTheCallIsConfirmedByTheNextOneWithoutScrollingAgain() {
        // Sharing four rows, or one row and a bridge.
        for ((pageStep, back) in listOf(9 to 0, 12 to 6)) for (direction in listOf("forward", "backward")) {
            step = pageStep
            swipe = back
            swipes = 0
            moves = 0
            offset = if (direction == "forward") 0 else 100
            var slow = true
            callback = { if (slow) now += 7000 }
            val first = start(direction, limit = 1, stop = false)
            val held = next(first)
            assertEquals(JsonPrimitive("time_limit"), held["stopReason"])
            assertEquals(1, moves)
            slow = false
            val page = next(held)
            // The scroll of the last call is confirmed, then this call sends its own.
            assertEquals("$pageStep $direction", emptyList<String>(), page.getValue("gaps").jsonArray.map { it.toString() })
            assertEquals(2, moves)
            val items = if (direction == "forward") data(first) + data(page) else data(page) + data(first)
            val from = if (direction == "forward") 0 else dataset.indexOf(items.first())
            assertEquals("$pageStep $direction", dataset.subList(from, from + items.size), items)
            assertTrue(items.size >= 13 + pageStep)
            collector.stop(engine, page)
        }
    }

    @Test fun aListMovedByTheUserMeanwhileIsNotTakenForTheMissingPage() {
        var slow = true
        callback = { if (slow) now += 7000 }
        val held = next(start(limit = 1, stop = false))
        slow = false
        offset = 300
        background++
        val page = next(held)
        assertEquals(JsonPrimitive("uncertain_overlap"), page["stopReason"])
        assertEquals(1, page.getValue("gaps").jsonArray.size)
    }

    @Test fun aBridgeThatRunsOutOfTimeGoesOnInTheNextCall() {
        step = 13
        swipe = 1
        // The second swipe back finds no time left.
        callback = { if (swipes == 1 && now < 100_000) now += 100_000 }
        val first = start(limit = 1, stop = false)
        val held = next(first)
        assertEquals(JsonPrimitive("time_limit"), held["stopReason"])
        assertEquals(emptyList<String>(), data(held))
        val page = next(held)
        assertEquals(emptyList<String>(), page.getValue("gaps").jsonArray.map { it.toString() })
        val items = data(first) + data(page)
        assertEquals(dataset.subList(0, items.size), items)
        assertTrue(items.size > 13)
    }

    @Test fun aBridgeAtTheEdgeOfTheListReportsTheEnd() {
        edges = true
        step = 12
        swipe = 6
        offset = 12
        val first = start("backward", stop = false)
        val page = next(first)
        assertEquals(JsonPrimitive("end"), page["stopReason"])
        assertEquals(dataset.subList(0, 25), data(page) + data(first))
        assertEquals(JsonPrimitive(1), page["bridgeCount"])
        assertEquals(0, offset)
    }

    @Test fun aBridgeThatDoesNotFitOrIsNotAllowedStaysUncertain() {
        // Too far a jump: the middle page does not touch the page before it.
        step = 25
        swipe = 6
        val far = next(start())
        assertEquals(JsonPrimitive("uncertain_overlap"), far["stopReason"])
        assertEquals(dataset.subList(25, 38), data(far))
        // It stops as soon as it is out of touch with the new page.
        assertEquals(2, swipes)
        assertEquals(1, moves)
        // Scroll-only permission never swipes.
        offset = 0
        step = 12
        val scoped = ControlEngine(port,{live},{false},"app",scrollOnly=true)
        val first = collector.start(scoped, buildJsonObject {
            put("snapshotId",scoped.screen().snapshotId); put("nodeId","1"); put("direction","forward")
        })
        assertEquals(JsonPrimitive("uncertain_overlap"), collector.next(scoped,first) { live }["stopReason"])
        assertEquals(2, swipes)
    }

    @Test fun aSwipeThatGoesBackTooFewRowsIsFollowedByAnother() {
        // A dense screen: one swipe is worth a single row, so three are needed for two common rows.
        for ((pageStep, back, expected) in listOf(Triple(12, 1, 1), Triple(13, 1, 2), Triple(14, 1, 3)))
            for (direction in listOf("forward", "backward")) {
                step = pageStep
                swipe = back
                swipes = 0
                offset = if (direction == "forward") 0 else 100
                val first = start(direction, limit = 1, stop = false)
                val page = next(first)
                assertEquals("$pageStep $direction", emptyList<String>(), page.getValue("gaps").jsonArray.map { it.toString() })
                assertEquals("$pageStep $direction", expected, swipes)
                val items = if (direction == "forward") data(first) + data(page) else data(page) + data(first)
                val from = if (direction == "forward") 0 else 100 - pageStep
                assertEquals("$pageStep $direction", dataset.subList(from, from + pageStep + 13), items)
                collector.stop(engine, page)
            }
        // Never more than three.
        step = 20
        swipe = 1
        swipes = 0
        offset = 0
        assertEquals(JsonPrimitive("uncertain_overlap"), next(start())["stopReason"])
        assertEquals(3, swipes)
    }

    @Test fun rowsThatGlideOnAfterTheSwipeAreReadAgain() {
        step = 12
        swipe = 1
        offset = 0
        // The list looks still between two frames, then glides one more row.
        var frames = 0
        callback = { if (swipes == 1 && ++frames == 3) { offset -= 2; background++ } }
        val first = start(limit = 1, stop = false)
        val page = next(first)
        assertEquals(JsonPrimitive("scroll_limit"), page["stopReason"])
        assertEquals(dataset.subList(0, 25), data(first) + data(page))
    }

    @Test fun aListThatStartsMovingLateIsWaitedForNotScrolledAgain() {
        // Nothing moves for two seconds after the scroll was taken.
        val fast = step
        step = 0
        var due = 0L
        callback = {
            if (moves == 1 && due == 0L) due = now + 2000
            if (due > 0L && now >= due) { offset += fast; background++; due = Long.MAX_VALUE }
        }
        val first = start(limit = 1, stop = false)
        val page = next(first)
        assertEquals(JsonPrimitive("scroll_limit"), page["stopReason"])
        assertEquals(1, moves)
        assertEquals(dataset.subList(0, 13 + fast), data(first) + data(page))
    }

    @Test fun aKeyboardThatClosesWhileScrollingLosesNoRow() {
        edges = true
        swipe = 5
        // The scroll keeps the keyboard and shares one row; the short swipe back closes it.
        for (direction in listOf("forward", "backward")) {
            fit = 6
            step = 5
            closesOn = "swipe"
            offset = if (direction == "forward") 20 else 25
            swipes = 0
            val first = start(direction, limit = 2, stop = false)
            var page = next(first)
            var items = if (direction == "forward") data(first) + data(page) else data(page) + data(first)
            assertEquals(direction, emptyList<String>(), page.getValue("gaps").jsonArray.map { it.toString() })
            page = next(page)
            items = if (direction == "forward") items + data(page) else data(page) + items
            val from = if (direction == "forward") 20 else dataset.indexOf(items.first())
            assertEquals(direction, dataset.subList(from, from + items.size), items)
            assertTrue(direction, items.size > 13)
            collector.stop(engine, page)
        }
    }

    @Test fun aListThatOnlyGotTallerContinuesFromItsNewRows() {
        // The scroll itself closes the keyboard and the list cannot move any further.
        edges = true
        fit = 6
        step = 0
        closesOn = "scroll"
        offset = 40
        val first = start(limit = 1, stop = false)
        val page = next(first)
        assertEquals(dataset.subList(40, 53), data(first) + data(page))
        assertTrue("cursor" in page)
        assertEquals(0, swipes)
    }

    @Test fun aTallerPageCountsOnlyWhenEveryEarlierRowIsThereOnceAndTogether() {
        fun rows(vararg values: String, dy: Int = 0) = values.mapIndexed { i, value ->
            Node("0.$i", value, "", emptyList(), "0 ${i * 10 + dy} 10 ${i * 10 + 10 + dy}", "item")
        }
        val before = rows("b", "c")
        assertEquals(2, OverlapMatcher.grown(before, rows("b", "c", "d", "e"), false))
        assertEquals(1, OverlapMatcher.grown(before, rows("a", "b", "c", "d", "e"), true))
        // Taller on the other side only: nothing new, but the position is known.
        assertEquals(0, OverlapMatcher.grown(before, rows("a", "b", "c"), false))
        // A missing or changed row, the same rows twice, no growth.
        assertNull(OverlapMatcher.grown(before, rows("b", "x", "c", "d"), false))
        assertNull(OverlapMatcher.grown(before, rows("b", "c", "b", "c", "d"), false))
        assertNull(OverlapMatcher.grown(before, rows("b", "c"), false))
        assertNull(OverlapMatcher.grown(rows("b", "b"), rows("b", "b", "d"), false))
        val apart = rows("b", "c", "d").toMutableList()
        apart[1] = apart[1].copy(bounds = "0 14 10 24")
        assertNull(OverlapMatcher.grown(before, apart, false))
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

    @Test fun aHoldAfterSomePagesReturnsThosePagesAndMovesNothingMore() {
        var ticks = 0
        callback = { if (++ticks == 3) held = true }
        val page = next(start(limit = 5))
        assertEquals(JsonPrimitive("paused"), page["stopReason"])
        assertEquals(dataset.subList(13, 22), data(page))
        assertEquals(2, moves)
        assertNull(page["cursor"])
        held = false
        assertEquals(2, moves)
        // Going on is a new collection from what is on the screen by then.
        assertEquals(dataset.subList(18, 31), data(start()))
    }

    @Test fun aNotificationOverTheListIsWaitedOut() {
        var ticks = 0
        for (code in listOf("obscured_window", "ambiguous_window", "no_screen")) {
            offset = 0; moves = 0; ticks = 0
            callback = { if (++ticks == 3) { refusal = code; refusals = 3 } }
            val page = next(start(limit = 3))
            assertEquals(JsonPrimitive("scroll_limit"), page["stopReason"])
            assertEquals(dataset.subList(13, 40), data(page))
            assertEquals(3, moves)
            collector.stop(engine, page)
        }
    }

    @Test fun rowsAlreadyReadSurviveWhateverEndsTheCollection() {
        var ticks = 0
        // The second scroll was sent, then another app came to the front.
        callback = { if (++ticks == 3) { refusal = "blocked_app"; refusals = 99 } }
        val left = next(start(limit = 3))
        assertEquals(JsonPrimitive("blocked_app"), left["stopReason"])
        assertEquals(dataset.subList(13, 22), data(left))
        assertEquals(JsonPrimitive(2), left["scrollCount"])
        assertEquals(JsonNull, left["hasMore"])
        refusals = 0
        // Words outside the list change just before a scroll: nothing more is sent, the rows stay.
        offset = 0; moves = 0; callback = {}
        val before = title
        val port = this.port
        var reads = 0
        val changing = ControlEngine(object : ScreenPort by port {
            // Two reads settle the first page, the third is the one the next scroll would be sent from.
            override fun read(): Screen { if (moves == 1 && ++reads == 3) title = "B"; return port.read() }
        }, { live }, { true }, "app")
        val first = collector.start(changing, buildJsonObject {
            put("snapshotId", changing.screen().snapshotId); put("nodeId", "1"); put("direction", "forward"); put("maxScrolls", 3)
        })
        val stopped = collector.next(changing, first) { live }
        title = before
        assertEquals(JsonPrimitive("context_changed"), stopped["stopReason"])
        assertEquals(dataset.subList(13, 22), data(stopped))
        assertEquals(1, moves)
    }

    @Test fun aListWithNothingReadYetStillRefusesAndRevocationIsNeverAPartialResult() {
        val first = start()
        refusal = "blocked_app"; refusals = 99
        assertEquals("blocked_app", assertThrows(Refused::class.java) { next(first) }.code)
        assertEquals(0, moves)
        refusals = 0
        var ticks = 0
        callback = { if (++ticks == 3) live = false }
        assertEquals("cancelled", assertThrows(Refused::class.java) { next(start(limit = 3)) }.code)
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
