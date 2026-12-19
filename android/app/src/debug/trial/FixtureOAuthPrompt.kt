package com.coredoit.coredoit_android_use

import android.app.AlertDialog
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import com.coredoit.coredoit_android_use.oauth.OAuthService

internal enum class FixtureWindow { CONSENT, CONNECTING, CODE, REVIEW, EXCHANGE, ACTION }

// Window.setTitle() updates the visible decor on Android 10, not necessarily
// the WindowManager title. Use only non-sensitive enum values for diagnostics.
internal fun AlertDialog.markFixtureWindow(stage: FixtureWindow) {
    window?.let { w ->
        w.attributes = w.attributes.apply { title = "CoredoitFixture:${stage.name}" }
    }
}

/** Only entered from the explicit P11 debug public-Fixture confirmation. */
internal class FixtureOAuthPrompt(
    private val activity: MainActivity,
    private val app: ControlApplication,
    private val epoch: Long,
    private val search: Boolean
) {
    val box: AlertDialog = AlertDialog.Builder(activity)
        .setTitle(if (search) "ChatGPT · Fixture 검색 요청" else "ChatGPT · Fixture 읽기 전용")
        .setMessage("네트워크 연결 중입니다.")
        .setNegativeButton("공개 중지", null)
        .setPositiveButton("승인하고 Fixture 열기", null)
        .create()
    private var auth: OAuthService? = null
    private var request: String? = null
    private var approved = false
    private var launched = false
    private var until = SystemClock.elapsedRealtime() + 60_000
    private val tick = Runnable { update() }

    fun show(onDismiss: () -> Unit) {
        box.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE or
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        box.setCanceledOnTouchOutside(false)
        box.setOnDismissListener {
            box.window?.decorView?.removeCallbacks(tick)
            box.setMessage("")
            if (!launched) app.stopIfCurrent(epoch)
            onDismiss()
        }
        box.show()
        box.markFixtureWindow(FixtureWindow.CONNECTING)
        box.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            visibility = View.GONE
            filterTouchesWhenObscured = true
            setOnClickListener {
                val flow = auth ?: return@setOnClickListener
                val id = request ?: return@setOnClickListener
                if (approved || !current() || !hasWindowFocus() ||
                    app.preparedAuth(epoch) !== flow || !flow.approve(id)) {
                    box.dismiss()
                    return@setOnClickListener
                }
                approved = true
                visibility = View.GONE
                stage(FixtureWindow.EXCHANGE, "기기 승인 완료 · ChatGPT의 토큰 교환을 기다립니다.", 60_000)
            }
        }
        update()
    }

    private fun current() = box.isShowing && !activity.isFinishing && !activity.isDestroyed &&
        UsbApprovalProvider.foreground === activity && SystemClock.elapsedRealtime() < until

    private fun stage(name: FixtureWindow, message: String, timeout: Long) {
        // Only fixed non-sensitive state names go to WindowManager, never codes or URLs.
        box.markFixtureWindow(name)
        box.setMessage(message)
        until = SystemClock.elapsedRealtime() + timeout
    }

    private fun update() {
        if (!current()) return box.dismiss()
        val flow = app.preparedAuth(epoch)
        if (auth == null) {
            if (flow != null) {
                if (flow.pending() != null || flow.accessId() != null) return box.dismiss()
                val code = runCatching { flow.issueCode() }.getOrNull() ?: return box.dismiss()
                auth = flow
                stage(FixtureWindow.CODE, "연결 코드: $code\n\n3분 안에 직접 연 ChatGPT 연결 웹페이지에 입력하세요. 채팅에는 보내지 마세요. 승인 요청이 오면 이 창이 바뀝니다.", 180_000)
            } else if (app.status(false).networkState !in setOf("starting", "verifying", "connected")) {
                return box.dismiss()
            }
        } else if (flow == null || flow !== auth) {
            return box.dismiss()
        } else if (approved) {
            if (flow.accessId() != null) {
                if (box.window?.decorView?.hasWindowFocus() != true) return box.dismiss()
                launched = runCatching { app.openPairedTarget(activity, epoch, flow) }.isSuccess
                return box.dismiss()
            }
        } else {
            val pending = flow.pending()
            if (request != null && request != pending?.id) return box.dismiss()
            if (request == null && pending != null) {
                if (pending.requestsActions && !search) return box.dismiss()
                // This flow only accepts the two pinned ChatGPT clients.
                val permission = if (pending.requestsActions)
                    "Fixture 화면 읽기 및 검색 입력·클릭 요청입니다. 실행할 때마다 직접 승인해야 합니다."
                else "읽기 전용입니다. 검색 입력·클릭 권한은 요청되지 않았습니다."
                request = pending.id
                stage(FixtureWindow.REVIEW, "직접 요청한 ChatGPT 연결인가요?\n\n$permission", 180_000)
                box.getButton(AlertDialog.BUTTON_POSITIVE).visibility = View.VISIBLE
            }
        }
        box.window?.decorView?.postDelayed(tick, 500)
    }
}
