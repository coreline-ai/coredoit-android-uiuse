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

    private fun inspect(service: AccessibilityService, snapshot: Snapshot, valid: () -> Boolean): Rect {
        val screen = snapshot.screen
        if (!valid() || screen.truncated) deny()
        val windows = service.windows
        try {
            val app = windows.singleOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION } ?: deny()
            if (app.id != screen.windowId || !app.isActive || !app.isFocused || app.isInPictureInPictureMode) deny()
            val area = Rect().also(app::getBoundsInScreen)
            if (area.isEmpty) deny()
            for (other in windows) {
                if (other === app) continue
                if (other.isActive || other.isFocused) deny()
                val overlap = Rect().also(other::getBoundsInScreen)
                if (other.layer < app.layer || !overlap.intersect(area)) continue
                if (Build.VERSION.SDK_INT >= 34 || other.type != AccessibilityWindowInfo.TYPE_SYSTEM) deny()
                // Crop the *entire* edge, not just the overlay's visible pixels.
                when {
                    overlap.height() <= area.height() / 10 && overlap.top == area.top ->
                        area.top = overlap.bottom
                    overlap.height() <= area.height() / 10 && overlap.bottom == area.bottom ->
                        area.bottom = overlap.top
                    overlap.width() <= area.width() / 10 && overlap.left == area.left ->
                        area.left = overlap.right
                    overlap.width() <= area.width() / 10 && overlap.right == area.right ->
                        area.right = overlap.left
                    else -> deny()
                }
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
            return area
        } finally {
            if (Build.VERSION.SDK_INT < 33) windows.forEach { it.recycle() }
        }
    }

    internal fun validate(service: AccessibilityService, snapshot: Snapshot, area: Rect, valid: () -> Boolean) {
        if (inspect(service, snapshot, valid) != area) deny()
    }

    /** Off-main only. Caller owns the returned bitmap and must recycle it. */
    fun capture(service: AccessibilityService, snapshot: Snapshot, valid: () -> Boolean): Frame {
        val area = inspect(service, snapshot, valid)
        if (Build.VERSION.SDK_INT >= 34) return window(service, snapshot, valid, area)
        val pixels = ProjectionService.frame(area, valid)
        try {
            if (inspect(service, snapshot, valid) != area || !valid()) deny()
            return Frame(snapshot, pixels, area.left, area.top)
        } catch (e: Throwable) {
            pixels.recycle()
            throw e
        }
    }

    @TargetApi(34)
    private fun window(service: AccessibilityService, snapshot: Snapshot, valid: () -> Boolean, area: Rect): Frame {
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
            if (buffer.width != area.width() || buffer.height != area.height() ||
                inspect(service, snapshot, valid) != area) deny()
            val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: deny()
            val copy = try { hardware.copy(Bitmap.Config.ARGB_8888, false) ?: deny() }
                       finally { hardware.recycle() }
            try {
                if (!valid()) deny()
                return Frame(snapshot, copy, area.left, area.top)
            } catch (failure: Throwable) {
                copy.recycle()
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

    internal fun scaled(width: Int, height: Int): Pair<Int, Int> {
        require(width > 0 && height > 0)
        val factor = minOf(1.0, 1280.0 / maxOf(width, height))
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
