package com.coredoit.coredoit_android_use.gesture

import com.coredoit.coredoit_android_use.engine.contract.Refused

/** No bitmaps or screen strings survive. A session owns exactly one preview grant. */
internal data class FrameState(
    val window: Int, val geometry: Geometry, val tree: List<Byte>,
    val aroundTarget: List<Byte>, val full: List<Byte>, val context: List<Byte>
) {
    fun compare(current: FrameState, afterReview: Boolean) {
        val failure = when {
            window != current.window -> "frame_window_changed"
            geometry.rotation != current.geometry.rotation -> "frame_rotated"
            geometry != current.geometry -> "frame_geometry_changed"
            tree != current.tree -> "frame_tree_changed"
            aroundTarget != current.aroundTarget -> "frame_target_changed"
            // Before manual approval, harmless pixel drift outside the guarded crop
            // can be reviewed. After approval the whole reviewed window must match.
            afterReview && full != current.full -> "frame_context_changed"
            else -> return
        }
        throw Refused(failure)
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
            prior.state.context != state.context) return false
        if (--prior.left > 0) permit = prior
        return true
    }

    fun clear() { permit = null }
}
