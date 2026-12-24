package com.coredoit.coredoit_android_use.text

import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import java.security.MessageDigest
import java.text.BreakIterator
import java.util.Locale
import kotlinx.serialization.json.*

internal fun invalid(): Nothing = throw Refused("invalid_arguments")
internal fun JsonObject.str(key: String, default: String? = null): String {
    if (key !in this) return default ?: invalid()
    return (get(key) as? JsonPrimitive)?.takeIf { it.isString && it.content.length in 1..256 }?.content ?: invalid()
}
/**
 * An upper bound on work (scrolls, characters, time). Above [max] it is lowered to [max], which
 * only does less; below 1, non-integers and strings are invalid.
 */
internal fun JsonObject.number(key: String, max: Int, default: Int = max): Int {
    if (key !in this) return default
    val value = get(key) as? JsonPrimitive ?: invalid()
    if (value.isString) invalid()
    val number = value.longOrNull ?: invalid()
    if (number < 1) invalid()
    return minOf(number, max.toLong()).toInt()
}

internal data class Box(val l: Int, val t: Int, val r: Int, val b: Int) {
    fun contains(other: Box) = l <= other.l && t <= other.t && r >= other.r && b >= other.b
    fun overlaps(o: Box) = l < o.r && r > o.l && t < o.b && b > o.t
    companion object {
        fun parse(value: String): Box {
            val n = value.trim().split(Regex("[, ]+")).map { it.toIntOrNull() ?: invalid() }
            if (n.size != 4 || n[0] >= n[2] || n[1] >= n[3]) invalid()
            return Box(n[0], n[1], n[2], n[3])
        }

        /** Where [node] is, or null: apps also have nodes without any width or height. */
        fun of(node: Node): Box? = runCatching { parse(node.bounds) }.getOrNull()
    }
}

internal fun selectedText(raw: String, start: Int, end: Int): String {
    if (start < 0 || end > raw.length || end <= start || end-start > 12000) invalid()
    val boundaries = BreakIterator.getCharacterInstance(Locale.ROOT)
    boundaries.setText(raw)
    if (!boundaries.isBoundary(start) || !boundaries.isBoundary(end)) invalid()
    return raw.substring(start,end)
}

internal fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).toList()
internal val Node.value get() = text.ifEmpty { description }

/** What an action left behind: new words, and on/off states by node id of the returned snapshot. Only what there is. */
internal fun JsonObjectBuilder.putChanges(words: List<String>, states: List<Node>, more: Boolean) {
    if (words.isNotEmpty()) putJsonArray("changedText") { words.forEach { add(it) } }
    if (states.isNotEmpty()) putJsonArray("changedState") {
        for (node in states) addJsonObject { put("id", node.id); put("checked", node.checked) }
    }
    if (more) put("moreChanges", true)
}

/** Tells the AI why part of the app is missing from this observation. */
internal fun JsonObjectBuilder.putKeyboard(screen: Screen) {
    screen.keyboard?.let { put("keyboard", it) }
}

/** One MCP session, no persisted content. A cursor is not an action reference. */
internal class TextReader {
    private data class Baseline(val id: String, val window: Int, val region: Box?,
                                val rows: Map<String, List<Byte>>)
    private data class Cursor(val key: String, val frame: String, val node: String,
                              val hash: List<Byte>, val offset: Int)
    private var previous: Baseline? = null
    private var page: Cursor? = null

    fun observe(engine: ControlEngine, args: JsonObject): JsonObject {
        val mode = args.str("mode", "text")
        val format = args.str("format", if (mode == "text") "plain" else "structured")
        if (mode !in listOf("text","ui","delta","region") ||
            format !in listOf("plain","compact","structured") ||
            (mode == "delta") != ("since" in args) || mode == "region" && "region" !in args) invalid()
        val region = args["region"]?.let { Box.parse(args.str("region")) }
        var budget = args.number("limit", 12000)
        val old = previous
        val delta = mode == "delta"
        // Checked before reading: a comparison that cannot work must not replace the caller's snapshot.
        if (delta && (old == null || old.id != args.str("since") || old.region != region))
            throw Refused("baseline_required")
        val frame = engine.screen()
        val screen = frame.screen
        if (delta && old?.window != screen.windowId) throw Refused("baseline_required")
        var partial = screen.truncated || screen.nodes.size > 256
        val hashes = linkedMapOf<String, List<Byte>>()
        val rows = mutableListOf<Node>()
        val clipped = mutableListOf<String>()
        for (n in screen.nodes.take(256)) {
            if (n.value.isEmpty() && n.actions.isEmpty() && n.checked == null) continue
            if (region != null) {
                val box = Box.of(n) ?: continue
                if (!region.contains(box)) {
                    if (box.overlaps(region) && n.value.isNotEmpty()) partial = true
                    continue
                }
            }
            if (n.obscured) { partial = true; continue }
            if (n.clipped) { partial = true; clipped.add(n.id) }
            val hash = digest(listOf(n.text,n.description,n.bounds,n.actions.joinToString(),n.checked.orEmpty()).joinToString { "${it.length}:$it" })
            hashes[n.id] = hash
            if (delta && old?.rows?.get(n.id) == hash) continue
            val cost = n.value.length + if (format == "structured" && n.text.isNotEmpty()) n.description.length else 0
            if (cost > budget) { partial = true; clipped.add(n.id); break }
            budget -= cost
            rows.add(n)
        }
        previous = if (partial) null else Baseline(frame.snapshotId, screen.windowId, region, hashes)
        page = null
        return buildJsonObject {
            put("snapshotId", frame.snapshotId)
            put("package", screen.packageName)
            put("truncated", partial)
            putKeyboard(screen)
            if (clipped.isNotEmpty()) putJsonArray("partialNodes") { clipped.distinct().forEach { add(it) } }
            if (delta && !partial) putJsonArray("removed") { (old!!.rows.keys - hashes.keys).forEach { add(it) } }
            if (format == "plain") put("text", rows.map { it.value }.filter { it.isNotEmpty() }.joinToString("\n"))
            else putJsonArray("items") {
                for (n in rows) if (format == "compact") addJsonArray { add(n.id); add(n.value); n.checked?.let { add(it) } }
                else addJsonObject {
                    put("id", n.id); put("bounds", n.bounds)
                    if (n.text.isNotEmpty()) put("text", n.text)
                    if (n.description.isNotEmpty()) put("description", n.description)
                    n.checked?.let { put("checked", it) }
                    if (n.actions.isNotEmpty()) putJsonArray("actions") { n.actions.forEach { add(it) } }
                }
            }
        }
    }

    fun read(engine: ControlEngine, args: JsonObject): JsonObject {
        val id = args.str("snapshotId")
        val node = args.str("nodeId")
        val limit = args.number("limit", 12000)
        val raw = engine.original(id, node)
        val hash = digest(raw)
        val start = if ("cursor" !in args) 0 else page?.takeIf {
            it.key == args.str("cursor") && it.frame == id && it.node == node && it.hash == hash
        }?.offset ?: throw Refused("stale_cursor")
        var end = minOf(start + limit, raw.length)
        if (end < raw.length) {
            val breaks = BreakIterator.getCharacterInstance(Locale.ROOT)
            breaks.setText(raw)
            if (!breaks.isBoundary(end)) end = breaks.preceding(end)
            if (end <= start) throw Refused("limit_too_small")
        }
        page = if (end == raw.length) null else Cursor(shortId(), id, node, hash, end)
        return buildJsonObject {
            put("text", raw.substring(start, end))
            put("hasMore", page != null)
            page?.let { put("cursor", it.key) }
        }
    }
}
