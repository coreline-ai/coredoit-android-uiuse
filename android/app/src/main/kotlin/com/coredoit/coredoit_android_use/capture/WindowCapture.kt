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

    @TargetApi(34)
    private fun inspect(service: AccessibilityService, snapshot: Snapshot, valid: () -> Boolean): Rect {
        val screen = snapshot.screen
        if (!valid() || screen.truncated) deny()
        val windows = service.windows
        val app = windows.singleOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION } ?: deny()
        if (app.id != screen.windowId || !app.isActive || !app.isFocused || app.isInPictureInPictureMode) deny()
        val area = Rect().also(app::getBoundsInScreen)
        if (area.isEmpty) deny()
        for (other in windows) {
            if (other === app) continue
            if (other.isActive || other.isFocused ||
                (other.layer >= app.layer && Rect.intersects(area, Rect().also(other::getBoundsInScreen)))) deny()
        }
        var count = 0
        fun checkNode(node: AccessibilityNodeInfo, depth: Int) {
            if (++count > 256 || depth > 24 || node.windowId != screen.windowId ||
                node.packageName?.toString() != screen.packageName || node.isPassword ||
                node.isAccessibilityDataSensitive || password(node.inputType)) deny()
            for (i in 0 until node.childCount) checkNode(node.getChild(i) ?: deny(), depth + 1)
        }
        checkNode(app.root ?: deny(), 0)
        if (!valid()) deny()
        return area
    }

    /** Off-main only. Caller owns the returned bitmap and must recycle it. */
    fun capture(service: AccessibilityService, snapshot: Snapshot, valid: () -> Boolean): Frame {
        if (Build.VERSION.SDK_INT < 34) throw Refused("unsupported_capture")
        val area = inspect(service, snapshot, valid)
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
                return Frame(snapshot, copy)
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
