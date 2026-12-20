package com.coredoit.coredoit_android_use.collection

import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.text.*
import kotlinx.serialization.json.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** Never use a global set: identical messages at different positions are distinct. */
internal object OverlapMatcher {
    fun overlap(before: List<Node>, after: List<Node>, backward: Boolean): Int {
        val left = if (backward) after else before
        val right = if (backward) before else after
        val candidates = (1..minOf(left.size,right.size)).filter { size ->
            (0 until size).all { left[left.size-size+it].value == right[it].value }
        }
        val n = candidates.singleOrNull() ?: return 0
        // Require two distinct consecutive anchors and visible progress.
        if (n >= minOf(left.size,right.size) || right.take(n).map { it.value }.distinct().size < 2) return 0
        val shifts = left.takeLast(n).zip(right.take(n)) { a, b ->
            if (a.resource != b.resource) return 0
            val x = Box.parse(a.bounds)
            val y = Box.parse(b.bounds)
            (x.l.toLong() - y.l) to (x.t.toLong() - y.t)
        }
        // A pinned header or inconsistent movement cannot establish continuity.
        return if (shifts.distinct().size == 1 && shifts.first() != (0L to 0L)) n else 0
    }
}

/** No background worker. Start returns the visible page and a stop handle.
 * Next runs a bounded batch; stop can revoke it without waiting for the serial lock.
 * Between requests only references, bounds, and digests survive. */
internal class ScrollCollector(private val now: () -> Long = { System.nanoTime()/1_000_000 }) {
    private class Job(
        val engine: ControlEngine, val node: String, val dir: String, val window: Int,
        val box: Box, val region: Box, val outside: List<Byte>, val resource: String,
        val max: Int, val chars: Int, val timeout: Int, val stop: List<Byte>?,
        var snapshot: String, var until: Long
    ) {
        val id = UUID.randomUUID().toString()
        var cursor = UUID.randomUUID().toString()
    }
    private val slot = AtomicReference<Job?>()
    private fun anchor(screen: Screen, id: String) = digest(screen.nodes.filterNot {
        it.id == id || it.id.startsWith("$id.")
    }.joinToString { it.toString() })

    private fun rows(job: Job, frame: Screen): List<Node> {
        val parent = frame.nodes.singleOrNull { it.id == job.node } ?: throw Refused("context_changed")
        if (frame.windowId != job.window || frame.truncated || parent.obscured ||
            parent.resource != job.resource || Box.parse(parent.bounds) != job.box ||
            anchor(frame, job.node) != job.outside) throw Refused("context_changed")
        return frame.nodes.filter { it.id.startsWith("${job.node}.") && it.value.isNotBlank() }
            .filter {
                val box = Box.parse(it.bounds)
                if (!job.region.overlaps(box)) return@filter false
                if (it.obscured || it.clipped || !job.region.contains(box)) throw Refused("partial_text")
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
        val region = args["region"]?.let { Box.parse(args.str("region")) } ?: box
        val dir = args.str("direction")
        if (!box.contains(region) || dir !in setOf("forward","backward")) invalid()
        val job = Job(engine,node,dir,frame.windowId,box,region,anchor(frame,node),parent.resource,
            args.number("maxScrolls",10,3),args.number("maxCharacters",12000),
            args.number("timeoutMs",20000,6000),args["stopText"]?.let { digest(args.str("stopText")) },
            id,now()+60_000)
        val items = rows(job,frame).map { it.value }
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
        if (!slot.compareAndSet(lookup(engine,args),null)) throw Refused("stale_cursor")
        return buildJsonObject { put("outcome","cancelled") }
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
        var frame = engine.verify(job.snapshot,job.node)
        var before = rows(job,frame)
        val backward = job.dir == "backward"
        while (count < job.max) {
            if (!valid()) return finish("timeout")
            allowed(engine)
            if ("scroll" !in frame.nodes.single { it.id == job.node }.actions) return finish("no_scroll")
            val outcome = engine.executeWhile(Command("scroll",job.snapshot,job.node,job.dir),::valid)
            if (outcome.outcome != "sent") return finish(outcome.errorCode ?: "unconfirmed")
            count++
            val settle = minOf(deadline,now()+1600)
            var prior: Screen? = null
            var after: List<Node>? = null
            while (valid() && now() < settle) {
                engine.awaitRevision(prior?.revision ?: frame.revision, 100)
                if (!valid()) break
                val snap = engine.screen()
                val next = rows(job,snap.screen)
                if (next.isNotEmpty() && next != before && prior == snap.screen) {
                    after = next
                    frame = snap.screen
                    job.snapshot = snap.snapshotId
                    break
                }
                prior = snap.screen
            }
            if (after == null) return finish(if (now() >= deadline) "timeout" else "no_stable_progress")
            val overlap = OverlapMatcher.overlap(before,after,backward)
            val added = (if (backward) after.dropLast(overlap) else after.drop(overlap)).map { it.value }
            if (output.sumOf { it.length } + added.sumOf { it.length } > job.chars)
                return finish("character_limit")
            if (backward) output.addAll(0,added) else output.addAll(added)
            removed += overlap
            if (overlap == 0) return finish("uncertain_overlap")
            if (job.stop != null && added.any { digest(it) == job.stop }) return finish("matched")
            before = after
        }
        return finish("scroll_limit")
    }

    private fun response(job: Job, items: List<String>, count: Int, removed: Int, reason: String): JsonObject {
        val more = reason == "ready" || reason == "scroll_limit"
        val uncertain = !more && reason != "matched"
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
