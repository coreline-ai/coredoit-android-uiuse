package com.coredoit.coredoit_android_use.capture

import android.accessibilityservice.AccessibilityService
import android.annotation.TargetApi
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.coredoit.coredoit_android_use.access.*
import com.coredoit.coredoit_android_use.advanced.Frame
import com.coredoit.coredoit_android_use.engine.contract.Refused
import com.coredoit.coredoit_android_use.engine.contract.Snapshot
import com.coredoit.coredoit_android_use.text.Box
import java.io.ByteArrayOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

object WindowCapture {
    internal fun password(type: Int): Boolean {
        val variation = type and InputType.TYPE_MASK_VARIATION
        return when (type and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    /** Something on the screen must not be shown, or cannot be told apart from that. Any other reason has its own code. */
    private fun deny(): Nothing = throw Refused("unsafe_capture")

    /** Only a secure window (6, Android 14 and later) is a reason to call the screen protected. */
    internal fun failure(error: Int) = if (error == 6) "unsafe_capture" else "capture_failed"

    /**
     * Crop one thin system bar glued to an edge of the capture area, or return null to deny.
     * The *entire* edge is removed, not just the bar's visible pixels.
     */
    internal fun edgeCrop(left: Int, top: Int, right: Int, bottom: Int,
                          barLeft: Int, barTop: Int, barRight: Int, barBottom: Int): IntArray? {
        val width = right - left
        val height = bottom - top
        val barWidth = barRight - barLeft
        val barHeight = barBottom - barTop
        val cropped = when {
            barHeight <= height / 10 && barTop == top -> intArrayOf(left, barBottom, right, bottom)
            barHeight <= height / 10 && barBottom == bottom -> intArrayOf(left, top, right, barTop)
            barWidth <= width / 10 && barLeft == left -> intArrayOf(barRight, top, right, bottom)
            barWidth <= width / 10 && barRight == right -> intArrayOf(left, top, barLeft, bottom)
            else -> return null
        }
        return cropped.takeIf { it[2] > it[0] && it[3] > it[1] }
    }

    /**
     * The new bottom edge above a keyboard docked to the bottom of the capture area, or null to deny.
     * Keys and suggestions never enter the image, and no gesture on it can press a key.
     */
    internal fun aboveKeyboard(left: Int, top: Int, right: Int, bottom: Int,
                               keyLeft: Int, keyTop: Int, keyRight: Int, keyBottom: Int): Int? =
        keyTop.takeIf { keyLeft == left && keyRight == right && keyBottom == bottom && keyTop - top >= 128 }

    /**
     * The part of [area] an image may show while a keyboard is at [keys], or null to deny. Docked:
     * everything above it. Floating or split: exactly the requested [region], if it stays clear of
     * the keyboard, so nothing else is even captured.
     */
    internal fun besideKeyboard(area: Box, keys: Box, region: Box?): Box? {
        val seen = keys.clip(area)
        if (isDockedIme(area.r - area.l, area.b, seen.r - seen.l, seen.b, null))
            return aboveKeyboard(area.l, area.t, area.r, area.b, seen.l, seen.t, seen.r, seen.b)
                ?.let { area.copy(b = it) }
        return region?.takeIf { area.contains(it) && !it.overlaps(keys) }
    }

    /**
     * Android captures a window with elevation, such as a dialog, together with the margin its shadow
     * is drawn in: the same width on every side. Returns that width (0 for none), or null to deny any
     * other size. The margin is cut off, so the image still shows only the checked window.
     */
    internal fun shadow(bufferWidth: Int, bufferHeight: Int, width: Int, height: Int): Int? {
        val extra = bufferWidth - width
        return (extra / 2).takeIf { extra in 0..512 && extra % 2 == 0 && bufferHeight - height == extra }
    }

    /**
     * Returns the application window bounds and the capturable area inside it. [lost] is reported
     * when a keyboard leaves no room for the requested [region].
     */
    private fun inspect(service: AccessibilityService, snapshot: Snapshot, valid: () -> Boolean,
                        region: Box?, lost: String): Pair<Rect, Rect> {
        val screen = snapshot.screen
        if (!valid() || screen.truncated) deny()
        val windows = service.windows
        try {
            val app = windows.singleOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION } ?: deny()
            if (app.id != screen.windowId || !app.isActive || !app.isFocused || app.isInPictureInPictureMode) deny()
            val bounds = Rect().also(app::getBoundsInScreen)
            if (bounds.isEmpty) deny()
            val area = Rect(bounds)
            val parts = mutableListOf<Box>()
            for (other in windows) {
                if (other === app) continue
                if (other.isActive || other.isFocused) deny()
                val overlap = Rect().also(other::getBoundsInScreen)
                if (other.layer < app.layer) continue
                if (other.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    parts.addAll(touchParts(other, Box(overlap.left, overlap.top, overlap.right, overlap.bottom)))
                    continue
                }
                if (!overlap.intersect(area)) continue
                // Only thin edge system bars are cropped, on every API level. Android 14 window
                // capture also renders the app content under them, which the user cannot see.
                if (other.type != AccessibilityWindowInfo.TYPE_SYSTEM) deny()
                val cropped = edgeCrop(area.left, area.top, area.right, area.bottom,
                    overlap.left, overlap.top, overlap.right, overlap.bottom) ?: deny()
                area.set(cropped[0], cropped[1], cropped[2], cropped[3])
            }
            // System bars first: a keyboard may end at the navigation bar or reach under it.
            val keyboard = keyboardOf(Box(bounds.left, bounds.top, bounds.right, bounds.bottom), parts)
            keyboard?.strip?.let { area.bottom = minOf(area.bottom, it.t) }
            val whole = Box(area.left, area.top, area.right, area.bottom)
            keyboard?.keys?.takeIf { it.overlaps(whole) }?.let { keys ->
                val free = besideKeyboard(whole, keys, region)
                    ?: throw Refused(if (region == null) "unsafe_capture" else lost)
                // One that is not docked can be dragged at any time: it must be where the snapshot saw it.
                if (free == region && screen.keyboard?.let(Box::parse) != keys) throw Refused("stale_snapshot")
                area.set(free.l, free.t, free.r, free.b)
            }
            var count = 0
            fun checkNode(node: AccessibilityNodeInfo, depth: Int) {
                if (++count > 256 || depth > 24 || node.windowId != screen.windowId ||
                    node.packageName?.toString() != screen.packageName || node.isPassword ||
                    (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive) || password(node.inputType)) deny()
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: deny()
                    try { checkNode(child, depth + 1) } finally { if (Build.VERSION.SDK_INT < 33) child.recycle() }
                }
            }
            val root = app.root ?: deny()
            try { checkNode(root, 0) } finally { if (Build.VERSION.SDK_INT < 33) root.recycle() }
            if (!valid()) deny()
            return bounds to area
        } finally {
            if (Build.VERSION.SDK_INT < 33) windows.forEach { it.recycle() }
        }
    }

    /** Last check before a gesture on an image of [region]: the same [area] must still be free. */
    internal fun validate(service: AccessibilityService, snapshot: Snapshot, area: Rect, region: Box,
                          valid: () -> Boolean) {
        val moved = "frame_geometry_changed"
        if (inspect(service, snapshot, valid, region, moved).second != area) throw Refused(moved)
    }

    /**
     * Off-main only. Caller owns the returned bitmap and must recycle it. While a floating keyboard
     * is up the frame covers only [region]; without one the capture is denied.
     */
    internal fun capture(service: AccessibilityService, snapshot: Snapshot, valid: () -> Boolean,
                         region: Box? = null, lost: String = "unsafe_region"): Frame {
        fun inspect() = inspect(service, snapshot, valid, region, lost)
        val checked = inspect()
        val area = checked.second
        if (Build.VERSION.SDK_INT >= 34) return window(service, snapshot, valid, checked, ::inspect)
        val pixels = ProjectionService.frame(area, valid)
        try {
            if (!valid()) throw Refused("cancelled")
            if (inspect() != checked) throw Refused("stale_snapshot")
            return Frame(snapshot, pixels, area.left, area.top)
        } catch (e: Throwable) {
            pixels.recycle()
            throw e
        }
    }

    /** Longer than the third of a second Android wants between two images of one window. */
    private const val PAUSE_MS = 400L

    /**
     * Android refuses a second image of a window taken too soon after the first. That says nothing about
     * what is on the screen, so [take] is asked once more after a pause. [take] returns the image, or null
     * and the error Android gave.
     */
    internal fun <T : Any> spaced(valid: () -> Boolean, pause: (Long) -> Unit = Thread::sleep,
                                  take: () -> Pair<T?, Int>): T {
        var (image, error) = take()
        if (image == null && error == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
            pause(PAUSE_MS)
            if (!valid()) throw Refused("cancelled")
            take().let { image = it.first; error = it.second }
        }
        return image ?: throw Refused(failure(error))
    }

    /**
     * Android 14 holds the receiver of an image only weakly: a garbage collection in this process between
     * the request and the image drops it, and no answer ever comes. So [ask] is repeated once when [reply]
     * is still empty after [first] ms, long after an image normally arrives. Whichever answer comes first is used.
     */
    internal fun <T> answered(reply: CompletableFuture<T>, valid: () -> Boolean, first: Long = 1_000,
                              rest: Long = 2_000, ask: () -> Unit): T {
        ask()
        try { return reply.get(first, TimeUnit.MILLISECONDS) } catch (_: TimeoutException) { }
        if (!valid()) throw Refused("cancelled")
        ask()
        return reply.get(rest, TimeUnit.MILLISECONDS)
    }

    @TargetApi(34)
    private fun window(service: AccessibilityService, snapshot: Snapshot, valid: () -> Boolean,
                       checked: Pair<Rect, Rect>, inspect: () -> Pair<Rect, Rect>): Frame {
        val (bounds, area) = checked
        var pending = CompletableFuture<Pair<AccessibilityService.ScreenshotResult?, Int>>()
        try {
            val result = spaced(valid) {
                val asked = CompletableFuture<Pair<AccessibilityService.ScreenshotResult?, Int>>()
                pending = asked
                answered(asked, valid) {
                    service.takeScreenshotOfWindow(snapshot.screen.windowId, service.mainExecutor,
                        object : AccessibilityService.TakeScreenshotCallback {
                            override fun onFailure(errorCode: Int) { asked.complete(null to errorCode) }
                            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                                if (!asked.complete(result to 0)) result.hardwareBuffer.close()
                            }
                        })
                }
            }
            val buffer = result.hardwareBuffer
            val margin = shadow(buffer.width, buffer.height, bounds.width(), bounds.height()) ?: deny()
            // The window moved or something came up beside it while the image was taken.
            if (inspect() != checked) throw Refused("stale_snapshot")
            val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: throw Refused("capture_failed")
            val copy = try { hardware.copy(Bitmap.Config.ARGB_8888, false) ?: throw Refused("capture_failed") }
                       finally { hardware.recycle() }
            var frame: Bitmap = copy
            try {
                // The window buffer covers the whole window; keep only the checked area.
                if (area != bounds || margin > 0) {
                    frame = Bitmap.createBitmap(copy, margin + area.left - bounds.left, margin + area.top - bounds.top,
                        area.width(), area.height())
                    if (frame !== copy) copy.recycle()
                }
                if (!valid()) throw Refused("cancelled")
                return Frame(snapshot, frame, area.left, area.top)
            } catch (failure: Throwable) {
                frame.recycle()
                if (frame !== copy && !copy.isRecycled) copy.recycle()
                throw failure
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw Refused("cancelled")
        } catch (e: Refused) {
            throw e
        } catch (_: TimeoutException) {
            throw Refused("capture_timeout")
        } catch (_: Exception) {
            throw Refused("capture_failed")
        } finally {
            // Complete first so that callbacks arriving after a timeout close their own buffer.
            pending.complete(null to 0)
            pending.getNow(null)?.first?.hardwareBuffer?.close()
        }
    }

    /** Longest side of an image sent to the AI, in JPEG pixels. */
    internal const val MAX_IMAGE_SIDE = 1024

    internal fun scaled(width: Int, height: Int): Pair<Int, Int> {
        require(width > 0 && height > 0)
        // About 0.6 of the tokens a 1280px image costs; taps still land within a screen pixel or two.
        val factor = minOf(1.0, MAX_IMAGE_SIDE.toDouble() / maxOf(width, height))
        return maxOf(1, (width * factor).toInt()) to maxOf(1, (height * factor).toInt())
    }

    fun jpeg(frame: Frame): ByteArray {
        val source = frame.bitmap
        val (width, height) = scaled(source.width, source.height)
        val image = Bitmap.createScaledBitmap(source, width, height, true)
        try {
            for (quality in listOf(90, 75, 60)) {
                val out = ByteArrayOutputStream()
                if (!image.compress(Bitmap.CompressFormat.JPEG, quality, out)) deny()
                if (out.size() in 1..1048576) return out.toByteArray()
            }
            throw Refused("image_too_large")
        } finally {
            if (image !== source) image.recycle()
        }
    }
}
