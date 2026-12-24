package com.coredoit.coredoit_android_use.access

import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import com.coredoit.coredoit_android_use.engine.contract.Refused
import com.coredoit.coredoit_android_use.text.Box
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal data class Stroke(val x1: Int, val y1: Int, val x2: Int, val y2: Int)

/** Direction-only node gestures are at most half as long as the clipped node. */
internal fun swipeStroke(x: Int, y: Int, width: Int, height: Int, direction: String): Stroke {
    val dx = (width / 4).coerceAtMost(180)
    val dy = (height / 4).coerceAtMost(180)
    if (dx < 32 || dy < 32) throw Refused("unsafe_gesture")
    return when (direction) {
        "up" -> Stroke(x, y + dy, x, y - dy)
        "down" -> Stroke(x, y - dy, x, y + dy)
        "right" -> Stroke(x - dx, y, x + dx, y)
        "left" -> Stroke(x + dx, y, x - dx, y)
        else -> throw Refused("invalid_direction")
    }
}

/** Everything a stroke may touch. */
internal fun Stroke.reach() = Box(minOf(x1, x2) - 16, minOf(y1, y2) - 16, maxOf(x1, x2) + 17, maxOf(y1, y2) + 17)

/**
 * The first place for this swipe that stays inside [bounds] and clear of [excluded]: the middle, else
 * lower or higher in the same node. A password field or a covered part is passed by, never crossed.
 */
internal fun clearStroke(bounds: Box, direction: String, excluded: List<Box>): Stroke? {
    val width = bounds.r - bounds.l
    val height = bounds.b - bounds.t
    val middle = swipeStroke(bounds.l + width / 2, bounds.t + height / 2, width, height, direction)
    val reach = middle.reach()
    val room = (height - (reach.b - reach.t)) / 2
    return listOf(0, room, -room, room / 2, -room / 2).map { middle.copy(y1 = middle.y1 + it, y2 = middle.y2 + it) }
        .firstOrNull { stroke -> bounds.contains(stroke.reach()) && excluded.none { it.overlaps(stroke.reach()) } }
}

internal fun dispatchSwipe(
    bounds: Rect,
    direction: String,
    excluded: List<Rect>,
    validate: () -> Unit,
) {
    fun box(rect: Rect) = Box(rect.left, rect.top, rect.right, rect.bottom)
    val stroke = clearStroke(box(bounds), direction, excluded.map(::box)) ?: throw Refused("unsafe_gesture")
    dispatchStroke(bounds, stroke, excluded, 300, validate = validate)
}

/** Between the end of one tap and the start of the next: Android takes 40 to 300 ms for a double tap. */
internal const val TAP_GAP_MS = 100L

/** When each of [taps] equal strokes starts. */
internal fun tapStarts(taps: Int, duration: Long) = List(taps) { it * (duration + TAP_GAP_MS) }

/** One gesture, checked once by [validate] right before it starts; [taps] equal strokes are sent as a whole. */
internal fun dispatchStroke(bounds: Rect, stroke: Stroke, excluded: List<Rect>, duration: Long, taps: Int = 1,
                            validate: () -> Unit) {
    val service = ControlService.instance ?: throw Refused("not_ready")
    val (x1,y1,x2,y2) = stroke
    val pathBounds = Rect(minOf(x1, x2), minOf(y1, y2), maxOf(x1, x2) + 1, maxOf(y1, y2) + 1)
    pathBounds.inset(-16, -16)
    if (!bounds.contains(pathBounds) || excluded.any { Rect.intersects(pathBounds, it) }) {
        throw Refused("unsafe_gesture")
    }
    val path = Path().apply {
        moveTo(x1.toFloat(), y1.toFloat())
        if (x1 != x2 || y1 != y2) lineTo(x2.toFloat(), y2.toFloat())
    }
    val starts = tapStarts(taps, duration)
    val gesture = GestureDescription.Builder().apply {
        for (start in starts) addStroke(GestureDescription.StrokeDescription(path, start, duration))
    }.build()
    val done = CountDownLatch(1)
    var completed = false
    val callback = object : GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription) {
            completed = true
            done.countDown()
        }
        override fun onCancelled(gestureDescription: GestureDescription) = done.countDown()
    }
    validate()
    if (ControlService.instance !== service) throw Refused("not_ready")
    if (!service.dispatchGesture(gesture, callback, null)) throw Refused("gesture_rejected")
    // After acceptance, cancellation or a missing callback leaves delivery uncertain.
    try {
        check(done.await(starts.last() + duration + 1500, TimeUnit.MILLISECONDS) && completed)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IllegalStateException(e)
    }
}
