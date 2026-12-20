package com.coredoit.coredoit_android_use.access

import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import com.coredoit.coredoit_android_use.engine.contract.Refused
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal data class Stroke(val x1: Int, val y1: Int, val x2: Int, val y2: Int)

/** Direction-only node gestures stay in the center half of the clipped node. */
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

internal fun dispatchSwipe(
    bounds: Rect,
    direction: String,
    excluded: List<Rect>,
    validate: () -> Unit,
) {
    val (x1, y1, x2, y2) = swipeStroke(
        bounds.centerX(), bounds.centerY(), bounds.width(), bounds.height(), direction,
    )
    dispatchStroke(bounds, Stroke(x1,y1,x2,y2), excluded, 300, validate)
}

internal fun dispatchStroke(bounds: Rect, stroke: Stroke, excluded: List<Rect>, duration: Long,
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
    val gesture = GestureDescription.Builder()
        .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
        .build()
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
        check(done.await(duration + 1500, TimeUnit.MILLISECONDS) && completed)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IllegalStateException(e)
    }
}
