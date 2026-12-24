package com.coredoit.coredoit_android_use.integration

import android.app.AlertDialog
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.WindowManager.LayoutParams
import android.widget.ImageView
import com.coredoit.coredoit_android_use.ApprovalPanel
import com.coredoit.coredoit_android_use.access.ControlService
import com.coredoit.coredoit_android_use.engine.contract.Refused
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Only the device owner can release the specific image or approve a local action. */
internal fun review(title: String, message: String, image: Bitmap?, valid: () -> Boolean, repeatRegion: Boolean = false): Boolean {
    val service = ControlService.instance ?: throw Refused("not_ready")
    val main = Handler(Looper.getMainLooper())
    val done = CountDownLatch(1)
    val repeated = AtomicBoolean()
    val allowed = AtomicBoolean()
    val closed = AtomicBoolean()
    var dialog: AlertDialog? = null
    // A cancellation may return before the UI thread dismisses the overlay.
    val preview = image?.copy(Bitmap.Config.ARGB_8888, false)
    if (image != null && preview == null) throw Refused("preview_failed")
    main.post {
        if (closed.get() || ControlService.instance !== service) {
            done.countDown()
            return@post
        }
        try {
            val box = AlertDialog.Builder(service, com.coredoit.coredoit_android_use.CoredoitStyle.THEME)
                .setTitle(title)
                .setNegativeButton("거절", null)
                .setPositiveButton("이번 한 번 허용") { owner, _ ->
                    allowed.set((owner as AlertDialog).window?.decorView?.hasWindowFocus() == true &&
                        !closed.get() && ControlService.instance === service && ControlService.ready())
                }
                .setOnDismissListener { done.countDown() }
            if (repeatRegion && preview != null) {
                // Short, so all three fit side by side on a small phone; the text says which two.
                box.setNeutralButton("2장 더 허용") { owner, _ ->
                    val ok = (owner as AlertDialog).window?.decorView?.hasWindowFocus() == true &&
                        !closed.get() && ControlService.instance === service && ControlService.ready()
                    repeated.set(ok)
                    allowed.set(ok)
                }
            }
            val panel = if (preview == null) null else ApprovalPanel(service, ImageView(service).apply {
                val metrics = service.resources.displayMetrics
                adjustViewBounds = true
                maxHeight = metrics.heightPixels / 2
                maxWidth = maxOf(metrics.widthPixels, metrics.heightPixels) * 2 / 5
                setImageBitmap(preview)
            }, listOf("" to message))
            if (panel == null) box.setMessage(message) else box.setView(panel)
            dialog = box.create().apply {
                window!!.setType(LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
                window!!.addFlags(LayoutParams.FLAG_SECURE)
                show()
                com.coredoit.coredoit_android_use.CoredoitStyle.apply(this)
                panel?.yieldTo(this)
                getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
                if (repeatRegion) getButton(AlertDialog.BUTTON_NEUTRAL)?.filterTouchesWhenObscured = true
            }
        } catch (_: RuntimeException) { done.countDown() }
    }
    try {
        // 45 seconds: an AI client usually gives up on a call after 60.
        for (i in 1..180) {
            if (!valid()) break
            if (done.await(250, TimeUnit.MILLISECONDS)) {
                if (allowed.get() && valid()) return repeated.get()
                break
            }
        }
        throw Refused("approval_denied")
    } finally {
        closed.set(true)
        main.post { dialog?.dismiss() }
    }
}
