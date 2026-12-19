package com.coredoit.coredoit_android_use

import android.app.*
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import com.coredoit.coredoit_android_use.session.ApprovalAttempt
import com.coredoit.coredoit_android_use.session.PrivateWindow

/** A notification can only open the manager; only its focused dialog can approve. */
internal object StandbyPrompt {
    private const val NOTICE = 105
    private const val CHANNEL = "private-pair"
    private val main = Handler(Looper.getMainLooper())
    private var pending: ApprovalAttempt? = null

    fun cancel() {
        main.post { pending?.fail("cancelled") }
    }

    fun ask(app: Application, window: PrivateWindow, number: String, label: String, paste: Boolean, valid: () -> Boolean): Boolean {
        val attempt = ApprovalAttempt(SystemClock::elapsedRealtime) {}
        val manager = app.getSystemService(NotificationManager::class.java)
        var box: AlertDialog? = null
        fun show() {
            if (!attempt.active()) return
            if (!valid()) return attempt.fail("expired")
            val activity = UsbApprovalProvider.foreground
            if (activity == null || !activity.hasWindowFocus() || activity.isFinishing || activity.isDestroyed) {
                main.postDelayed({ show() }, 250)
                return
            }
            val scope = if (window.control) "화면 읽기 및 제어" else "화면 읽기만"
            val warning = if (paste) "\n시험 항목 붙여넣기 · 클립보드 덮어쓰기" else ""
            val dialog = AlertDialog.Builder(activity)
                .setTitle("$label · 사설망 연결 승인")
                .setMessage("대상: ${window.target}\n권한: $scope · 최대 10분$warning\n\n연결 번호  $number\n직접 요청하고 컴퓨터와 번호가 같을 때만 승인하세요. 승인하면 기존 연결은 종료됩니다.")
                .setNegativeButton("거절") { _, _ -> attempt.fail("declined") }
                .setPositiveButton("연결 승인") { _, _ ->
                    if (UsbApprovalProvider.foreground === activity &&
                        box?.window?.decorView?.hasWindowFocus() == true && valid()) {
                        attempt.focused()
                        attempt.grant("approved")
                    } else attempt.fail("expired")
                }.create()
            box = dialog
            UsbApprovalProvider.dialog = dialog
            dialog.setOnDismissListener { attempt.fail("dismissed") }
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            try {
                dialog.show()
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
                attempt.shown()
                fun tick() {
                    if (!dialog.isShowing || !attempt.active()) return
                    if (dialog.window?.decorView?.hasWindowFocus() == true) attempt.focused()
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).text = "연결 승인 (${attempt.remainingSeconds()}초)"
                    main.postDelayed({ tick() }, 500)
                }
                tick()
            } catch (_: WindowManager.BadTokenException) { attempt.fail("display_failed") }
        }
        main.post {
            if (pending != null || UsbApprovalProvider.dialog != null || !attempt.active() || !valid()) {
                attempt.fail("busy")
                return@post
            }
            pending = attempt
            if (UsbApprovalProvider.foreground == null && manager.areNotificationsEnabled()) {
                val open = PendingIntent.getActivity(app, NOTICE,
                    Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                    PendingIntent.FLAG_IMMUTABLE)
                manager.createNotificationChannel(NotificationChannel(CHANNEL, "무선 연결 요청",
                    NotificationManager.IMPORTANCE_HIGH))
                val note = Notification.Builder(app, CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle("사설망 연결 요청").setContentText("관리 앱에서 연결 번호를 확인하세요.")
                    .setContentIntent(open).setVisibility(Notification.VISIBILITY_SECRET)
                    .setTimeoutAfter(30_000).setAutoCancel(true).build()
                try { manager.notify(NOTICE, note) } catch (_: SecurityException) { }
            }
            show()
        }
        return try {
            attempt.await() == "approved" && valid()
        } finally {
            attempt.fail("interrupted")
            main.post {
                if (pending === attempt) {
                    pending = null
                    manager.cancel(NOTICE)
                    if (UsbApprovalProvider.dialog === box) UsbApprovalProvider.dialog = null
                    box?.dismiss()
                }
            }
        }
    }
}
