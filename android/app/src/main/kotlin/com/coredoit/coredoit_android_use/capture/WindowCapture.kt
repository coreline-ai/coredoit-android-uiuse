package com.coredoit.coredoit_android_use.capture

import android.accessibilityservice.AccessibilityService
import android.annotation.TargetApi
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.coredoit.coredoit_android_use.advanced.Frame
import com.coredoit.coredoit_android_use.engine.contract.Refused
import com.coredoit.coredoit_android_use.engine.contract.Snapshot
import java.io.ByteArrayOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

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

    private fun deny(): Nothing = throw Refused("unsafe_capture")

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

    /** Returns the application window bounds and the capturable area inside it. */
    private fun inspect(service: AccessibilityService, snapshot: Snapshot, valid: () -> Boolean): Pair<Rect, Rect> {
        val screen = snapshot.screen
        if (!valid() || screen.truncated) deny()
        val windows = service.windows
        try {
            val app = windows.singleOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION } ?: deny()
            if (app.id != screen.windowId || !app.isActive || !app.isFocused || app.isInPictureInPictureMode) deny()
            val bounds = Rect().also(app::getBoundsInScreen)
            if (bounds.isEmpty) deny()
            val area = Rect(bounds)
            for (other in windows) {
                if (other === app) continue
                if (other.isActive || other.isFocused) deny()
                val overlap = Rect().also(other::getBoundsInScreen)
                if (other.layer < app.layer || !overlap.intersect(area)) continue
                // Only thin edge system bars are cropped, on every API level. Android 14 window
                // capture also renders the app content under them, which the user cannot see.
                if (other.type != AccessibilityWindowInfo.TYPE_SYSTEM) deny()
                val cropped = edgeCrop(area.left, area.top, area.right, area.bottom,
                    overlap.left, overlap.top, overlap.right, overlap.bottom) ?: deny()
                area.set(cropped[0], cropped[1], cropped[2], cropped[3])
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

    internal fun validate(service: AccessibilityService, snapshot: Snapshot, area: Rect, valid: () -> Boolean) {
        if (inspect(service, snapshot, valid).second != area) deny()
    }

    /** Off-main only. Caller owns the returned bitmap and must recycle it. */
    fun capture(service: AccessibilityService, snapshot: Snapshot, valid: () -> Boolean): Frame {
        val checked = inspect(service, snapshot, valid)
        val area = checked.second
        if (Build.VERSION.SDK_INT >= 34) return window(service, snapshot, valid, checked)
        val pixels = ProjectionService.frame(area, valid)
        try {
            if (inspect(service, snapshot, valid) != checked || !valid()) deny()
            return Frame(snapshot, pixels, area.left, area.top)
        } catch (e: Throwable) {
            pixels.recycle()
            throw e
        }
    }

    @TargetApi(34)
    private fun window(service: AccessibilityService, snapshot: Snapshot, valid: () -> Boolean,
                       checked: Pair<Rect, Rect>): Frame {
        val (bounds, area) = checked
        val pending = CompletableFuture<AccessibilityService.ScreenshotResult?>()
        try {
            service.takeScreenshotOfWindow(snapshot.screen.windowId, service.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onFailure(errorCode: Int) { pending.complete(null) }
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        if (!pending.complete(result)) result.hardwareBuffer.close()
                    }
                })
            val result = pending.get(3, TimeUnit.SECONDS) ?: deny()
            val buffer = result.hardwareBuffer
            if (buffer.width != bounds.width() || buffer.height != bounds.height() ||
                inspect(service, snapshot, valid) != checked) deny()
            val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: deny()
            val copy = try { hardware.copy(Bitmap.Config.ARGB_8888, false) ?: deny() }
                       finally { hardware.recycle() }
            var frame: Bitmap = copy
            try {
                // The window buffer covers the whole window; keep only the checked area.
                if (area != bounds) {
                    frame = Bitmap.createBitmap(copy, area.left - bounds.left, area.top - bounds.top,
                        area.width(), area.height())
                    if (frame !== copy) copy.recycle()
                }
                if (!valid()) deny()
                return Frame(snapshot, frame, area.left, area.top)
            } catch (failure: Throwable) {
                frame.recycle()
                if (frame !== copy && !copy.isRecycled) copy.recycle()
                throw failure
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw Refused("cancelled")
        } catch (_: Exception) {
            deny()
        } finally {
            // Complete first so that callbacks arriving after a timeout close their own buffer.
            pending.complete(null)
            pending.getNow(null)?.hardwareBuffer?.close()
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
