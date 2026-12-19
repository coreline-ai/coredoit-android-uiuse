package com.coredoit.coredoit_android_use

import android.app.AlertDialog
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.WindowManager
import com.coredoit.coredoit_android_use.access.ControlService
import com.coredoit.coredoit_android_use.engine.ActionConsent

/** Main thread only. The focused prompt blocks screen reads until dismissed. */
internal object FixtureActionPrompt {
    fun show(item: ActionConsent.Request, current: () -> Boolean, decide: (Boolean) -> Unit) {
        val service = ControlService.instance
        if (service == null || !ControlService.ready() || !current()) return decide(false)
        val box = AlertDialog.Builder(ContextThemeWrapper(service, android.R.style.Theme_Material_Dialog_Alert))
            .setTitle("Coredoit · ChatGPT 검색 요청")
            .setMessage(item.summary + "\n\n직접 요청한 동작 한 건만 승인하세요.")
            .setNegativeButton("거절", null)
            .setPositiveButton("이번 한 번 승인", null)
            .create()
        val window = box.window ?: return decide(false)
        window.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        box.setCanceledOnTouchOutside(false)
        fun valid() = ControlService.instance === service && ControlService.ready() &&
            SystemClock.elapsedRealtime() < item.deadline && current()
        var accepted = false
        box.setOnDismissListener {
            if (current()) decide(accepted && valid())
        }
        try {
            box.show()
            box.markFixtureWindow(FixtureWindow.ACTION)
            val approve = box.getButton(AlertDialog.BUTTON_POSITIVE)
            approve.filterTouchesWhenObscured = true
            approve.setOnClickListener {
                accepted = window.decorView.hasWindowFocus() && valid()
                box.dismiss()
            }
            fun update() {
                if (!box.isShowing) return
                if (!valid()) return box.dismiss()
                val seconds = (item.deadline - SystemClock.elapsedRealtime() + 999) / 1000
                approve.text = "이번 한 번 승인 (${seconds}초)"
                approve.postDelayed({ update() }, 500)
            }
            update()
        } catch (_: RuntimeException) {
            if (box.isShowing) box.dismiss() else decide(false)
        }
    }
}
