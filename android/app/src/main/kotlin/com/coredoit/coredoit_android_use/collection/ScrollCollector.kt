package com.coredoit.coredoit_android_use.collection

import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.text.*
import kotlinx.serialization.json.*
import java.util.UUID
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
        val dx = mutableSetOf<Long>()
        val dy = mutableSetOf<Long>()
        left.takeLast(n).zip(right.take(n)) { a, b ->
            if (a.resource != b.resource) return 0
            val x = Box.parse(a.bounds)
            val y = Box.parse(b.bounds)
            move(x, leftList, y, rightList, { it.l }, { it.r })?.let(dx::add)
            move(x, leftList, y, rightList, { it.t }, { it.b })?.let(dy::add)
        }
        // A pinned header or inconsistent movement cannot establish continuity.
        if (dx.size > 1 || dy.size > 1) return 0
        return if ((dx.firstOrNull() ?: 0L) != 0L || (dy.firstOrNull() ?: 0L) != 0L) n else 0
    }
}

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
        val id = UUID.randomUUID().toString()
        var cursor = UUID.randomUUID().toString()
        // The rows of the last page returned, to re-anchor after unrelated accessibility events.
        var rows: List<Node> = emptyList()
    }
    private val slot = AtomicReference<Job?>()
    // Everything outside the list, without geometry: a collapsing app bar moves and resizes
    // nodes but keeps the same nodes, words and actions. Any other change is a new context.
    private fun anchor(screen: Screen, id: String) = digest(screen.nodes.filterNot {
        it.id == id || it.id.startsWith("$id.")
    }.joinToString("\n") { listOf(it.id, it.text, it.description, it.resource, it.actions, it.obscured).toString() })

    private fun rows(job: Job, frame: Screen): List<Node> {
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
                val row = Box.parse(it.bounds)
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
        job.cursor = UUID.randomUUID().toString()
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
        fun finish(reason: String): JsonObject {
            if (slot.get() !== job || !live()) throw Refused("cancelled")
            return response(job,output,count,removed,reason)
        }
        var frame = try {
            engine.verify(job.snapshot,job.node)
        } catch (e: Refused) {
            if (e.code != "stale_snapshot") throw e
            reanchor(job) ?: throw Refused("context_changed")
        }
        fun list(screen: Screen) = Box.parse(screen.nodes.single { it.id == job.node }.bounds)
        var before = rows(job,frame)
        var beforeList = list(frame)
        val backward = job.dir == "backward"
        while (count < job.max) {
            if (!valid()) return finish("timeout")
            allowed(engine)
            if ("scroll" !in frame.nodes.single { it.id == job.node }.actions) return finish("no_scroll")
            var outcome = engine.executeWhile(Command("scroll",job.snapshot,job.node,job.dir),::valid)
            var anchors = 0
            // not_sent with stale_snapshot means the scroll was refused before dispatch.
            while (outcome.outcome == "not_sent" && outcome.errorCode == "stale_snapshot" && anchors < 2 && valid()) {
                anchors++
                frame = reanchor(job) ?: return finish("context_changed")
                beforeList = list(frame)
                outcome = engine.executeWhile(Command("scroll",job.snapshot,job.node,job.dir),::valid)
            }
            // The platform offers no scroll in this direction: the list is at its edge. Nothing was sent.
            if (outcome.outcome == "not_sent" && outcome.errorCode == "unsupported_action") return finish("end")
            if (outcome.outcome != "sent") return finish(outcome.errorCode ?: "unconfirmed")
            count++
            val settle = minOf(deadline,now()+1600)
            var prior: Screen? = null
            var after: List<Node>? = null
            while (valid() && now() < settle) {
                engine.awaitRevision(prior?.revision ?: frame.revision, 100)
                if (!valid()) break
                // The list is still moving if even a bounded re-read was torn; wait, never re-scroll.
                val snap = try {
                    engine.screen()
                } catch (e: Refused) {
                    if (e.code != "stale_snapshot") throw e
                    prior = null
                    continue
                }
                // After a scroll, a changed context ends the batch with the pages already read.
                val next = try {
                    rows(job,snap.screen)
                } catch (e: Refused) {
                    if (e.code != "context_changed" && e.code != "partial_text") throw e
                    return finish(e.code)
                }
                if (next.isNotEmpty() && next != before && prior == snap.screen) {
                    after = next
                    frame = snap.screen
                    job.snapshot = snap.snapshotId
                    break
                }
                prior = snap.screen
            }
            if (after == null) return finish(if (now() >= deadline) "timeout" else "no_stable_progress")
            val lists = beforeList to list(frame)
            val overlap = OverlapMatcher.overlap(before,after,backward,lists)
            if (overlap == 0 && OverlapMatcher.exhausted(before,after,backward,lists)) {
                removed += after.size
                job.rows = after
                return finish("end")
            }
            val added = (if (backward) after.dropLast(overlap) else after.drop(overlap)).map { it.value }
            if (output.sumOf { it.length } + added.sumOf { it.length } > job.chars)
                return finish("character_limit")
            if (backward) output.addAll(0,added) else output.addAll(added)
            removed += overlap
            if (overlap == 0) return finish("uncertain_overlap")
            before = after
            beforeList = lists.second
            job.rows = after
            if (job.stop != null && added.any { digest(it) == job.stop }) return finish("matched")
        }
        return finish("scroll_limit")
    }

    private fun response(job: Job, items: List<String>, count: Int, removed: Int, reason: String): JsonObject {
        val more = reason == "ready" || reason == "scroll_limit"
        val uncertain = !more && reason != "matched" && reason != "end"
        if (more) job.until = now()+60_000 else slot.compareAndSet(job,null)
        return buildJsonObject {
            put("collectionId",job.id)
            if (more) put("cursor",job.cursor)
            put("direction",job.dir)
            put("scrollCount",count)
            put("overlapRemoved",removed)
            put("stopReason",reason)
            put("truncated",uncertain)
            if (uncertain) put("hasMore",JsonNull) else put("hasMore",more)
            putJsonArray("gaps") { if (uncertain) add(reason) }
            putJsonArray("items") { items.forEach { add(it) } }
        }
    }
}
