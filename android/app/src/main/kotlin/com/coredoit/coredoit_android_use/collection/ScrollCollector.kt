package com.coredoit.coredoit_android_use.collection

import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.text.*
import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicReference

/** Never use a global set: identical messages at different positions are distinct. */
internal object OverlapMatcher {
    /** [lists] are the list bounds when [before] and [after] were read, to tell rows cut by its edge. */
    fun overlap(before: List<Node>, after: List<Node>, backward: Boolean, lists: Pair<Box, Box>? = null): Int =
        continuity(before, after, backward, whole = false, lists)

    /** Every row after the scroll repeats the page before it, moved uniformly, and the page
     * lost rows on the leading side: the list moved but showed nothing new, its end. */
    fun exhausted(before: List<Node>, after: List<Node>, backward: Boolean, lists: Pair<Box, Box>? = null): Boolean =
        after.size < before.size && continuity(before, after, backward, whole = true, lists) == after.size

    // A row cut by the list edge reports only its visible part. Measure the movement on an edge
    // that neither read cut; a row spanning the list on this axis tells nothing about it.
    private fun move(a: Box, aList: Box?, b: Box, bList: Box?, start: (Box) -> Int, end: (Box) -> Int): Long? {
        fun cutStart(row: Box, list: Box?) = list != null && start(row) <= start(list)
        fun cutEnd(row: Box, list: Box?) = list != null && end(row) >= end(list)
        return when {
            !cutStart(a, aList) && !cutStart(b, bList) -> start(a).toLong() - start(b)
            !cutEnd(a, aList) && !cutEnd(b, bList) -> end(a).toLong() - end(b)
            else -> null
        }
    }

    private fun continuity(before: List<Node>, after: List<Node>, backward: Boolean, whole: Boolean,
                           lists: Pair<Box, Box>?): Int {
        val left = if (backward) after else before
        val right = if (backward) before else after
        val leftList = if (backward) lists?.second else lists?.first
        val rightList = if (backward) lists?.first else lists?.second
        val candidates = (1..minOf(left.size,right.size)).filter { size ->
            (0 until size).all { left[left.size-size+it].value == right[it].value }
        }
        val n = candidates.singleOrNull() ?: return 0
        // Require two distinct consecutive anchors and visible progress (or, at the end, none).
        if ((if (whole) n != after.size else n >= minOf(left.size,right.size)) ||
            right.take(n).map { it.value }.distinct().size < 2) return 0
        val (dx, dy) = moved(left.takeLast(n), leftList, right.take(n), rightList) ?: return 0
        return if (dx != 0L || dy != 0L) n else 0
    }

    // How far the same rows moved between two reads (0 when no edge tells), or null when they are
    // not the same rows or did not move together, as with a pinned header.
    private fun moved(a: List<Node>, aList: Box?, b: List<Node>, bList: Box?): Pair<Long, Long>? {
        val dx = mutableSetOf<Long>()
        val dy = mutableSetOf<Long>()
        a.zip(b) { p, q ->
            if (p.resource != q.resource) return null
            val x = Box.parse(p.bounds)
            val y = Box.parse(q.bounds)
            move(x, aList, y, bList, { it.l }, { it.r })?.let(dx::add)
            move(x, aList, y, bList, { it.t }, { it.b })?.let(dy::add)
        }
        if (dx.size > 1 || dy.size > 1) return null
        return (dx.firstOrNull() ?: 0L) to (dy.firstOrNull() ?: 0L)
    }

    /** The list got taller, as when scrolling closes a keyboard, and now shows every row of
     * [before] and more: how many of those lie past it in this direction (0 is still a known
     * position), or null. All of [before] must appear once, in order and moved together, so
     * nothing between can be missing. */
    fun grown(before: List<Node>, after: List<Node>, backward: Boolean, lists: Pair<Box, Box>? = null): Int? {
        if (after.size <= before.size || before.map { it.value }.distinct().size < 2) return null
        val at = (0..after.size - before.size).filter { i ->
            before.indices.all { before[it].value == after[i + it].value }
        }.singleOrNull() ?: return null
        moved(before, lists?.first, after.subList(at, at + before.size), lists?.second) ?: return null
        return if (backward) at else after.size - before.size - at
    }

    /** [between] was read between [before] and [after] and must overlap each of them by the full
     * rule. Returns how many rows the two pages share and the rows only [between] showed. */
    fun join(before: List<Node>, between: List<Node>, after: List<Node>, backward: Boolean,
             beforeList: Box, betweenList: Box, afterList: Box): Pair<Int, List<Node>>? {
        val near = overlap(before, between, backward, beforeList to betweenList)
        val far = overlap(after, between, !backward, afterList to betweenList)
        if (near == 0 || far == 0) return null
        val shared = near + far - between.size
        if (shared <= 0) return 0 to
            if (backward) between.subList(far, between.size - near) else between.subList(near, between.size - far)
        if (shared >= minOf(before.size, after.size)) return null
        val left = if (backward) after else before
        val right = if (backward) before else after
        if (left.takeLast(shared).map { it.value } != right.take(shared).map { it.value }) return null
        return shared to emptyList()
    }

    /** Places [after] against [before] when both were read next to [between]: the difference in
     * rows past [between], or null when either does not overlap it by the full rule. Tells a page
     * that only moved within a row (same rows, nothing new) from an unknown one. */
    fun advance(before: List<Node>, between: List<Node>, after: List<Node>, backward: Boolean,
                beforeList: Box, betweenList: Box, afterList: Box): Int? {
        val old = overlap(before, between, !backward, beforeList to betweenList)
        val new = overlap(between, after, backward, betweenList to afterList)
        if (old == 0 || new == 0) return null
        // Rows past [between], nearest first.
        fun past(page: List<Node>, n: Int) =
            (if (backward) page.dropLast(n).reversed() else page.drop(n)).map { it.value }
        val a = past(before, old)
        val b = past(after, new)
        val common = minOf(a.size, b.size)
        return if (a.take(common) == b.take(common)) b.size - a.size else null
    }
}

/** How long one movement may take to show a stable page, and how often a page is looked for between two others. */
private const val SETTLE_MS = 4000L
private const val BRIDGE_LOOKS = 3
/** Something came up over the list for a moment, such as a notification. The list itself may still be there. */
private val COVERED = setOf("stale_snapshot", "obscured_window", "ambiguous_window", "no_screen")
private const val COVERED_MS = 50L
/** The list can no longer be followed, or the owner holds the session. Rows read so far are still right, and scrolls sent so far did happen. */
private val LOST = COVERED + setOf("context_changed", "partial_text", "wrong_target", "blocked_app", "read_failed", "paused")

/** No background worker. Start returns the visible page and a stop handle.
 * Next runs a bounded batch; stop can revoke it without waiting for the serial lock.
 * Between requests only references, bounds, and digests survive. */
internal class ScrollCollector(private val now: () -> Long = { System.nanoTime()/1_000_000 }) {
    private class Job(
        val engine: ControlEngine, val node: String, val dir: String, val window: Int,
        val region: Box?, val outside: List<Byte>, val resource: String,
        val max: Int, val chars: Int, val timeout: Int, val stop: List<Byte>?,
        var snapshot: String, var until: Long
    ) {
        val id = shortId()
        var cursor = shortId()
        // The rows of the last page returned, to re-anchor after unrelated accessibility events.
        var rows: List<Node> = emptyList()
        // After a bridge the screen shows a page between two returned ones; continuity of the
        // next page is still measured from the last page returned.
        var base: Pair<List<Node>, Box>? = null
        // The page shown was read but not returned: its bridge did not fit in the last call.
        var pending = false
        // A movement was sent, but time ran out before the page it leads to was proven. It is looked for
        // first in the next call; continuity is still measured from [base], and nothing is sent twice.
        var sent = false
        // What a keyboard covered at the last read. A page scroll can then skip more than the part that shows.
        var keyboard: String? = null
    }
    private val slot = AtomicReference<Job?>()
    // Everything outside the list, without geometry: a collapsing app bar moves and resizes
    // nodes but keeps the same nodes, words and actions. Any other change is a new context.
    private fun anchor(screen: Screen, id: String) = digest(screen.nodes.filterNot {
        it.id == id || it.id.startsWith("$id.")
    }.joinToString("\n") { listOf(it.id, it.text, it.description, it.resource, it.actions, it.obscured).toString() })

    private fun rows(job: Job, frame: Screen): List<Node> {
        job.keyboard = frame.keyboard
        val parent = frame.nodes.singleOrNull { it.id == job.node } ?: throw Refused("context_changed")
        // Without an explicit region, read whatever the list shows now; continuity still
        // comes only from the overlap of consecutive rows.
        val box = Box.parse(parent.bounds)
        val region = job.region ?: box
        if (frame.windowId != job.window || frame.truncated || parent.obscured ||
            parent.resource != job.resource || !box.contains(region) ||
            anchor(frame, job.node) != job.outside) throw Refused("context_changed")
        val inside = frame.nodes.filter { it.id.startsWith("${job.node}.") }
        // Visible text only: a container labelled by text in its own descendants keeps a
        // description for screen readers, and apps reuse containers without updating it.
        val texts = inside.filter { it.text.isNotBlank() }.map { it.id }
        return inside.filter { it.value.isNotBlank() &&
                (it.text.isNotBlank() || texts.none { id -> id.startsWith(it.id + ".") }) }
            .filter {
                val row = Box.of(it) ?: return@filter false
                if (!region.overlaps(row)) return@filter false
                if (it.obscured || it.clipped || !region.contains(row)) throw Refused("partial_text")
                true
            }
    }

    private fun allowed(engine: ControlEngine) {
        if (!engine.status().canControl && !engine.canBrowse()) throw Refused("read_only")
    }

    fun start(engine: ControlEngine, args: JsonObject): JsonObject {
        allowed(engine)
        val existing = slot.get()
        if (existing?.engine === engine && now() < existing.until) throw Refused("collection_busy")
        val id = args.str("snapshotId")
        val node = args.str("nodeId")
        val frame = engine.verify(id, node)
        val parent = frame.nodes.single { it.id == node }
        if ("scroll" !in parent.actions) throw Refused("invalid_node")
        val box = Box.parse(parent.bounds)
        val region = args["region"]?.let { Box.parse(args.str("region")) }
        val dir = args.str("direction")
        if (!box.contains(region ?: box) || dir !in setOf("forward","backward")) invalid()
        val job = Job(engine,node,dir,frame.windowId,region,anchor(frame,node),parent.resource,
            args.number("maxScrolls",10,3),args.number("maxCharacters",12000),
            args.number("timeoutMs",20000,6000),args["stopText"]?.let { digest(args.str("stopText")) },
            id,now()+60_000)
        job.rows = rows(job,frame)
        val items = job.rows.map { it.value }
        if (items.isEmpty()) throw Refused("no_text")
        if (items.sumOf { it.length } > job.chars) throw Refused("limit_too_small")
        if (!slot.compareAndSet(existing,job)) throw Refused("collection_busy")
        return response(job,items,0,0,if (items.any { digest(it) == job.stop }) "matched" else "ready")
    }

    private fun lookup(engine: ControlEngine, args: JsonObject): Job {
        val job = slot.get() ?: throw Refused("stale_cursor")
        if (job.engine !== engine || job.id != args.str("collectionId") || now() >= job.until)
            throw Refused("stale_cursor")
        return job
    }

    fun stop(engine: ControlEngine, args: JsonObject): JsonObject {
        val job = slot.get()
        // A failed or finished collection is already gone; stopping it is not an error.
        if (job == null || job.engine !== engine || job.id != args.str("collectionId") || now() >= job.until ||
            !slot.compareAndSet(job,null)) return buildJsonObject { put("outcome","not_active") }
        return buildJsonObject { put("outcome","cancelled") }
    }

    // Background events (a collapsing toolbar, a ticking clock) advance the screen revision after
    // a page settled, so the stored reference goes stale although the rows did not change. Only
    // a fresh read with exactly the same rows may replace it; nothing is scrolled to find out.
    private fun reanchor(job: Job): Screen? {
        val fresh = try {
            job.engine.screen()
        } catch (e: Refused) {
            if (e.code == "stale_snapshot") return null
            throw e
        }
        if (rows(job, fresh.screen) != job.rows) return null
        job.snapshot = fresh.snapshotId
        return fresh.screen
    }

    fun next(engine: ControlEngine, args: JsonObject, live: () -> Boolean): JsonObject {
        val job = lookup(engine,args)
        if (job.cursor != args.str("cursor")) throw Refused("stale_cursor")
        job.cursor = shortId()
        try {
            return batch(job,live)
        } catch (ex: Exception) {
            slot.compareAndSet(job,null)
            throw ex
        }
    }

    private fun batch(job: Job, live: () -> Boolean): JsonObject {
        val engine = job.engine
        val deadline = now() + minOf(job.timeout.toLong(), engine.taskRemaining?.invoke() ?: Long.MAX_VALUE)
        fun valid() = slot.get() === job && now() < deadline && live()
        val output = mutableListOf<String>()
        var removed = 0
        var count = 0
        var bridges = 0
        fun finish(reason: String): JsonObject {
            if (slot.get() !== job || !live()) throw Refused("cancelled")
            return response(job,output,count,removed,reason,bridges)
        }
        fun look(): Screen? {
            while (valid()) try {
                return engine.screen().also { job.snapshot = it.snapshotId }.screen
            } catch (e: Refused) {
                if (e.code !in COVERED) throw e
                if (e.code != "stale_snapshot") Thread.sleep(COVERED_MS)
            }
            return null
        }
        var late = job.sent
        job.sent = false
        var frame = if (late) look() ?: return finish("timeout") else try {
            engine.verify(job.snapshot,job.node)
        } catch (e: Refused) {
            if (e.code != "stale_snapshot") throw e
            reanchor(job) ?: throw Refused("context_changed")
        }
        fun list(screen: Screen) = Box.parse(screen.nodes.single { it.id == job.node }.bounds)
        var shown = if (late) job.rows else rows(job,frame)
        // Something was sent and the page it leads to has not been read yet.
        var moving = late
        var before = job.base?.first ?: shown
        var beforeList = job.base?.second ?: list(frame)
        val backward = job.dir == "backward"
        // Sends one movement. not_sent with stale_snapshot means it was refused before dispatch.
        fun move(action: String, value: String): Outcome? {
            var outcome = engine.executeWhile(Command(action,job.snapshot,job.node,value),::valid)
            var anchors = 0
            while (outcome.outcome == "not_sent" && outcome.errorCode == "stale_snapshot" && anchors < 2 && valid()) {
                anchors++
                frame = reanchor(job) ?: return null
                // Only when the page shown is also the one continuity is measured from.
                if (action == "scroll" && job.base == null) beforeList = list(frame)
                outcome = engine.executeWhile(Command(action,job.snapshot,job.node,value),::valid)
            }
            if (outcome.outcome == "sent") moving = true
            return outcome
        }
        // The list cannot go further, but its last rows may still be behind a keyboard it runs on under.
        fun edge() = finish(if (!backward && frame.behind.any { it == job.node || it.startsWith("${job.node}.") })
            "behind_keyboard" else "end")
        // Waits for a stable page that differs from the one shown, or reports why there is none.
        fun settled(): Pair<List<Node>?, String> {
            // A page is usually there within a second. A busy device can take longer to even begin moving.
            val settle = minOf(deadline,now()+SETTLE_MS)
            var prior: Screen? = null
            var covered: String? = null
            while (valid() && now() < settle) {
                engine.awaitRevision(prior?.revision ?: frame.revision, 100)
                if (!valid()) break
                // The list is still moving if even a bounded re-read was torn; wait, never re-scroll.
                val snap = try {
                    engine.screen()
                } catch (e: Refused) {
                    if (e.code !in COVERED) throw e
                    covered = e.code.takeIf { it != "stale_snapshot" }
                    if (covered != null) Thread.sleep(COVERED_MS)
                    prior = null
                    continue
                }
                covered = null
                // After a scroll, a changed context ends the batch with the pages already read.
                val next = try {
                    rows(job,snap.screen)
                } catch (e: Refused) {
                    if (e.code != "context_changed" && e.code != "partial_text") throw e
                    return null to e.code
                }
                if (next.isNotEmpty() && next != shown && prior == snap.screen) {
                    frame = snap.screen
                    job.snapshot = snap.snapshotId
                    job.rows = next
                    shown = next
                    moving = false
                    return next to ""
                }
                prior = snap.screen
            }
            return null to if (now() >= deadline) "timeout" else covered ?: "no_stable_progress"
        }
        // A page scroll can leave a single common row, too little to prove continuity. A short
        // swipe back toward the page we came from shows rows between the two; it stays inside
        // content already passed, needs full control, and the overlap rule is not relaxed. How many
        // rows one swipe is worth depends on the screen density and on how far the list glides on.
        fun bridgeable(after: List<Node>) = engine.status().canControl &&
            "swipe" in frame.nodes.single { it.id == job.node }.actions &&
            Box.parse(after.last().bounds).t >= Box.parse(after.first().bounds).b
        fun bridge(after: List<Node>, afterList: Box): Pair<Int, List<Node>>? {
            repeat(BRIDGE_LOOKS) {
                if (!valid()) return null
                // Refused because the rows moved on by themselves: they were still gliding, so look again.
                val swiped = move("swipe", if (backward) "up" else "down")
                if (swiped != null && swiped.outcome != "sent") return null
                if (swiped != null) bridges++
                val between = settled().first ?: return null
                val betweenList = list(frame)
                // Usually the swipe stops between the two pages. If the scroll itself barely moved, it
                // goes back past both: then compare how far each page reaches beyond it.
                (OverlapMatcher.join(before,between,after,backward,beforeList,betweenList,afterList)
                    ?: OverlapMatcher.advance(before,between,after,backward,beforeList,betweenList,afterList)
                        ?.takeIf { it >= 0 }?.let { after.size - it to emptyList<Node>() })?.let { return it }
                // Already out of touch with the new page: going on would only prove less.
                if (OverlapMatcher.overlap(after,between,!backward,afterList to betweenList) == 0) return null
            }
            return null
        }
        // Once a scroll is sent, running out of time loses the position. Stop before the next
        // scroll instead, while the shown page is known, and let the caller continue from it.
        var slowest = 2000L
        var read = false
        try { while (count < job.max || job.pending) {
            if (read && deadline - now() < slowest) return finish("time_limit")
            if (!valid()) return finish("timeout")
            allowed(engine)
            if ("scroll" !in frame.nodes.single { it.id == job.node }.actions) return finish("no_scroll")
            val resumed = job.pending
            job.pending = false
            val carried = late
            late = false
            // Out of time with a known position: the next call starts by confirming the page that shows.
            fun carry(): JsonObject {
                job.base = before to beforeList
                if (moving) job.sent = true else job.pending = true
                return finish("time_limit")
            }
            val from = shown
            val fromList = list(frame)
            if (!resumed) {
                val began = now()
                if (!carried) {
                    val outcome = move("scroll",job.dir) ?: return finish("context_changed")
                    // The platform offers no scroll in this direction: the list is at its edge. Nothing was sent.
                    if (outcome.outcome == "not_sent" && outcome.errorCode == "unsupported_action") return edge()
                    if (outcome.outcome != "sent") return finish(outcome.errorCode ?: "unconfirmed")
                    count++
                }
                val (page, problem) = settled()
                if (page == null) return if (problem == "timeout" && !carried) carry() else finish(problem)
                slowest = maxOf(slowest, now() - began)
            }
            read = true
            val after = shown
            val afterList = list(frame)
            val lists = beforeList to afterList
            var shared = OverlapMatcher.overlap(before,after,backward,lists)
            // Back from a bridge onto rows already returned, perhaps moved by less than a row.
            if (shared == 0 && job.base != null && !resumed) {
                val gained = OverlapMatcher.advance(before,from,after,backward,beforeList,fromList,afterList)
                if (gained != null && gained > 0) shared = after.size - gained
                else if (gained != null) {
                    removed += after.size
                    if (gained == 0) {
                        job.base = null
                        before = after
                        beforeList = afterList
                    }
                    continue
                }
            }
            if (shared == 0 && OverlapMatcher.exhausted(before,after,backward,lists)) {
                removed += after.size
                return edge()
            }
            // Rows of this page that the last one already had, when the list only got taller.
            if (shared == 0) OverlapMatcher.grown(before,after,backward,lists)?.let { shared = after.size - it }
            val bridging = shared == 0 && bridgeable(after)
            // Not enough time to confirm this page: keep it for the next call instead of guessing.
            val again = resumed || carried
            if (bridging && !again && deadline - now() < 2000) return carry()
            val joined = if (bridging) bridge(after,afterList) else null
            if (bridging && joined == null && !again && now() >= deadline) return carry()
            // The short swipe can close a keyboard: the taller list may then show the whole last
            // page and more, and the collection goes on from what is on the screen now.
            val grown = if (!bridging || joined != null) null
                else OverlapMatcher.grown(before,shown,backward,beforeList to list(frame))
            val page = if (grown == null) after else shown
            shared = joined?.first ?: grown?.let { page.size - it } ?: shared
            val fresh = if (backward) page.dropLast(shared) + joined?.second.orEmpty()
                else joined?.second.orEmpty() + page.drop(shared)
            val added = fresh.map { it.value }
            if (output.sumOf { it.length } + added.sumOf { it.length } > job.chars)
                return finish("character_limit")
            if (backward) output.addAll(0,added) else output.addAll(added)
            removed += shared
            if (shared == 0 && joined == null) return finish("uncertain_overlap")
            before = page
            beforeList = if (grown == null) afterList else list(frame)
            job.base = if (joined == null) null else after to afterList
            if (job.stop != null && added.any { digest(it) == job.stop }) return finish("matched")
        } } catch (e: Refused) {
            if (count == 0 && output.isEmpty() || e.code !in LOST) throw e
            return finish(e.code)
        }
        return finish("scroll_limit")
    }

    private fun response(job: Job, items: List<String>, count: Int, removed: Int, reason: String,
                         bridges: Int = 0): JsonObject {
        val more = reason == "ready" || reason == "scroll_limit" || reason == "time_limit"
        val uncertain = !more && reason != "matched" && reason != "end"
        if (more) job.until = now()+60_000 else slot.compareAndSet(job,null)
        return buildJsonObject {
            put("collectionId",job.id)
            if (more) put("cursor",job.cursor)
            put("direction",job.dir)
            put("scrollCount",count)
            put("overlapRemoved",removed)
            if (bridges > 0) put("bridgeCount",bridges)
            put("stopReason",reason)
            put("truncated",uncertain)
            if (uncertain) put("hasMore",JsonNull) else put("hasMore",more)
            putJsonArray("gaps") { if (uncertain) add(reason) }
            if (uncertain) job.keyboard?.let { put("keyboard",it) }
            putJsonArray("items") { items.forEach { add(it) } }
        }
    }
}
