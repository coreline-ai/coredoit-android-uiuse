package com.coredoit.coredoit_android_use.gesture

import com.coredoit.coredoit_android_use.engine.contract.Refused
import com.coredoit.coredoit_android_use.text.Box

/** Side of one pixel fingerprint tile, in screen pixels. */
internal const val TILE = 32
/** Pixels around a gesture path that must stay unchanged until dispatch. */
internal const val GUARD = 48

/** Further gestures one autonomous frame allows after the first; 0 restores single use. */
internal const val FRAME_REUSE = 20

/** Where one accessibility node is and a fingerprint of what it shows. No screen strings survive. */
internal data class NodePrint(val box: Box, val print: Long)

/** FNV-1a over UTF-8: a fingerprint, never kept together with the text it came from. */
internal fun fingerprint(value: String): Long {
    var hash = -0x340d631b7bdddcdbL
    for (byte in value.toByteArray()) hash = (hash xor (byte.toLong() and 0xff)) * 0x100000001b3L
    return hash
}

/** The screen box a gesture from (x,y) to (u,v) may touch, plus the guard margin. */
internal fun guardBox(x: Int, y: Int, u: Int, v: Int) =
    Box(minOf(x,u)-GUARD, minOf(y,v)-GUARD, maxOf(x,u)+GUARD, maxOf(y,v)+GUARD)

/**
 * No bitmaps or screen strings survive. A session owns exactly one preview grant.
 * Fingerprints over the whole picture are taken only where they are compared; a missing one never counts as equal.
 */
internal data class FrameState(
    val window: Int, val geometry: Geometry, val tree: List<Byte>,
    val aroundTarget: List<Byte>, val full: List<Byte>, val context: List<Byte>,
    // Per-tile fingerprints of the capture area, row-major, [columns] tiles per row.
    val tiles: List<Long> = emptyList(), val columns: Int = 0,
    // Per-node place and content fingerprints, for gestures that reuse this frame.
    val nodes: List<NodePrint> = emptyList()
) {
    /**
     * A later gesture on the same frame (autonomous mode). The AI chose it from this image, so
     * the pixels and the accessibility nodes around the new target must still be the ones it
     * saw; text elsewhere (a calculator display) may change. Window, rotation and geometry are
     * compared in full. Missing fingerprints block.
     */
    fun compareContinuation(current: FrameState, guard: Box) {
        val failure = when {
            window != current.window -> "frame_window_changed"
            geometry.rotation != current.geometry.rotation -> "frame_rotated"
            geometry != current.geometry -> "frame_geometry_changed"
            nodes.isEmpty() || current.nodes.isEmpty() || near(nodes, guard) != near(current.nodes, guard) ->
                "frame_tree_changed"
            changedNear(current, guard) -> "frame_target_changed"
            else -> return
        }
        throw Refused(failure)
    }

    private fun near(prints: List<NodePrint>, guard: Box) = prints.filter { it.box.overlaps(guard) }
        .sortedWith(compareBy({ it.box.l }, { it.box.t }, { it.box.r }, { it.box.b }, { it.print }))

    /**
     * With a [guard], pixels are compared only in the tiles a gesture can reach: a blinking
     * caret or ticking clock elsewhere no longer blocks a tap. Window, rotation, geometry and
     * the accessibility tree are always compared in full.
     */
    fun compare(current: FrameState, afterReview: Boolean, guard: Box? = null) {
        val failure = when {
            window != current.window -> "frame_window_changed"
            geometry.rotation != current.geometry.rotation -> "frame_rotated"
            geometry != current.geometry -> "frame_geometry_changed"
            tree != current.tree -> "frame_tree_changed"
            guard != null -> if (changedNear(current, guard)) "frame_target_changed" else return
            aroundTarget.isEmpty() || aroundTarget != current.aroundTarget -> "frame_target_changed"
            // Before manual approval, harmless pixel drift outside the guarded crop
            // can be reviewed. After approval the whole reviewed window must match.
            afterReview && (full.isEmpty() || full != current.full) -> "frame_context_changed"
            else -> return
        }
        throw Refused(failure)
    }

    internal fun changedNear(current: FrameState, guard: Box): Boolean {
        val area = geometry.area
        if (columns <= 0 || tiles.isEmpty() || current.columns != columns || current.tiles.size != tiles.size)
            return true
        val l = maxOf(guard.l, area.l)
        val t = maxOf(guard.t, area.t)
        val r = minOf(guard.r, area.r)
        val b = minOf(guard.b, area.b)
        if (l >= r || t >= b) return true
        val rows = tiles.size / columns
        for (row in ((t - area.t) / TILE)..minOf(rows - 1, (b - 1 - area.t) / TILE))
            for (column in ((l - area.l) / TILE)..minOf(columns - 1, (r - 1 - area.l) / TILE))
                if (tiles[row * columns + column] != current.tiles[row * columns + column]) return true
        return false
    }

    fun smallRegion(): Boolean {
        val box = geometry.crop
        val area = geometry.area
        return (box.r-box.l).toLong()*(box.b-box.t)*4 <= (area.r-area.l).toLong()*(area.b-area.t)
    }
}

internal class PreviewGrant(private val now: () -> Long) {
    private class Permit(val engine: Any, val state: FrameState, val until: Long,
                         val live: () -> Boolean, var left: Int = 2)
    private var permit: Permit? = null

    fun allow(engine: Any, state: FrameState, valid: () -> Boolean) {
        permit = if (state.smallRegion() && valid()) Permit(engine,state,now()+60_000,valid) else null
    }

    fun consume(engine: Any, state: FrameState): Boolean {
        val prior = permit ?: return false
        permit = null
        if (prior.engine !== engine || now() >= prior.until || !prior.live() ||
            prior.state.window != state.window || prior.state.geometry != state.geometry ||
            state.context.isEmpty() || prior.state.context != state.context) return false
        if (--prior.left > 0) permit = prior
        return true
    }

    fun clear() { permit = null }
}
