package com.coredoit.coredoit_android_use

import android.app.*
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import com.coredoit.coredoit_android_use.session.ApprovalAttempt
import com.coredoit.coredoit_android_use.session.PrivateWindow
import com.coredoit.coredoit_android_use.session.approvalScope

/** A notification can only open the manager; only its focused dialog can approve. */
internal object StandbyPrompt {
    private const val NOTICE = 105
    private const val CHANNEL = "private-pair"
    private val main = Handler(Looper.getMainLooper())
    private var pending: ApprovalAttempt? = null

    fun cancel() {
        main.post { pending?.fail("cancelled") }
    }

    fun ask(app: Application, window: PrivateWindow, number: String, label: String, paste: Boolean,
            valid: () -> Boolean, openTarget: ((MainActivity) -> Boolean)? = null): String? {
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
            val scope = when {
                window.launchOnly -> "앱 목록 검색과 앱 열기만 합니다. 화면 읽기·조작은 할 수 없습니다."
                window.scroll -> "화면을 읽고 목록을 스크롤하기만 합니다."
                else -> approvalScope(window.control, emptySet())
            }
            val repeated = if (window.launchOnly || window.control || window.workflow || paste) null else
                CoredoitStyle.checkbox(activity).apply {
                    text = "이 연결로 같은 앱의 위 권한 반복 허용 · 대기 종료까지 최대 ${window.minutes}분, 작업당 10분. 화면을 끄면 종료"
                    isChecked = false
                }
            val confirm = if (window.launchOnly) "실행 전용 승인" else if (openTarget == null) "연결 승인" else "승인하고 앱 열기"
            val panel = ApprovalPanel(activity, ApprovalPanel.number(activity, number), listOfNotNull(
                "사용할 앱" to if (window.launchOnly) window.target else ApprovalPanel.app(label, window.target),
                "할 수 있는 일" to scope,
                if (paste) "주의" to "시험 항목을 붙여넣습니다. 클립보드를 덮어씁니다." else null,
                "시간" to "작업 한 번에 최대 10분 · 세션 중지를 누르거나 화면을 끄면 바로 끝납니다.",
                "" to "승인하면 기존 연결은 종료됩니다." +
                    if (openTarget == null) "" else " 선택한 앱이 바로 열립니다. 반복 갱신 때는 다시 열지 않습니다.",
            ), repeated)
            val dialog = AlertDialog.Builder(activity, CoredoitStyle.THEME)
                .setView(panel)
                .setTitle("$label · 연결을 승인할까요?")
                .setNegativeButton("거절") { _, _ -> attempt.fail("declined") }
                .setPositiveButton(confirm) { _, _ ->
                    if (UsbApprovalProvider.foreground === activity &&
                        box?.window?.decorView?.hasWindowFocus() == true && valid()) {
                        attempt.focused()
                        val choice = if (repeated?.isChecked == true) "repeat_read" else "approved"
                        if (openTarget == null) attempt.grant(choice)
                        else attempt.approveAndOpen(choice) { openTarget(activity) }
                    } else attempt.fail("expired")
                }.create()
            box = dialog
            UsbApprovalProvider.dialog = dialog
            dialog.setOnDismissListener { attempt.fail("dismissed") }
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            try {
                dialog.show()
                CoredoitStyle.apply(dialog)
                panel.yieldTo(dialog)
                CoredoitStyle.announce(dialog)
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
                attempt.shown()
                fun tick() {
                    if (!dialog.isShowing || !attempt.active()) return
                    if (dialog.window?.decorView?.hasWindowFocus() == true) attempt.focused()
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).text = "$confirm (${attempt.remainingSeconds()}초)"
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
            attempt.await()?.takeIf { valid() }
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
