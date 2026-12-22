package com.coredoit.coredoit_android_use

import android.app.AlertDialog
import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.*
import android.view.WindowManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import com.coredoit.coredoit_android_use.access.ControlService
import com.coredoit.coredoit_android_use.session.SessionPreparation
import com.coredoit.coredoit_android_use.session.ApprovalAttempt

class UsbApprovalProvider : ContentProvider() {
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        check(Binder.getCallingUid() == 2000) // Android shell
        val denied = Bundle.EMPTY
        if (Looper.myLooper() == Looper.getMainLooper()) return denied
        if (BuildConfig.DEBUG && Lab.usb && method == "approval_status") {
            val event = lastEvent
            val code = if (SystemClock.elapsedRealtime() - event.second < 120_000) event.first else "idle"
            return Bundle().apply { putString("state", code) }
        }
        if (BuildConfig.DEBUG && Lab.usb &&
            method in setOf(Lab.prepare, Lab.finish)) {
            val future = CompletableFuture<String>()
            val app = context!!.applicationContext as ControlApplication
            Handler(Looper.getMainLooper()).post {
                if (future.isDone) return@post
                val activity = foreground
                val read = preparedRead
                val state = when {
                    busy.get() -> "busy"
                    method == Lab.finish -> {
                        if (read != null && app.preparedGrant(read, false) != null && app.stopIfCurrent(read)) {
                            preparedRead = null
                            "stopped"
                        } else "not_prepared_read"
                    }
                    !ControlService.connected -> "accessibility"
                    !ControlService.ready() -> "locked"
                    activity == null || !activity.hasWindowFocus() -> "no_focus"
                    else -> activity.preparation.prepare(arg, app.idleEpoch()).also {
                        if (it == "ready") record("prepared")
                    }
                }
                future.complete(state)
            }
            val state = try { future.get(3, TimeUnit.SECONDS) }
                catch (_: TimeoutException) { future.cancel(false); "timeout" }
            return Bundle().apply { putString("state", state) }
        }
        if (method != "approve") return denied
        // Old bridges stop waiting after 36s. Only opt-in P11 debug clients allow longer.
        return prompt(null, extended = BuildConfig.DEBUG && Lab.usb &&
            arg == Lab.extended)
    }

    companion object {
        @Volatile internal var foreground: MainActivity? = null
        internal var dialog: AlertDialog? = null
        private val busy = AtomicBoolean()
        private var preparedRead: Long? = null

        @Volatile private var lastEvent = "idle" to 0L

        private fun record(code: String) {
            lastEvent = code to SystemClock.elapsedRealtime()
        }

        private fun denied(code: String) = Bundle().apply { putString("state", code) }

        private fun startPrepared(activity: MainActivity, req: SessionPreparation.Request,
                                 attempt: ApprovalAttempt) {
            val app = activity.application as ControlApplication
            fun current() = foreground === activity && ControlService.ready()
            // The one-shot preparation was consumed before display. Revalidate its session,
            // not its preparation TTL: the visible approval deadline is now authoritative.
            if (!current() || req.epoch != app.idleEpoch()) {
                attempt.fail("preparation_invalid")
                return
            }
            if (!attempt.beginStart()) {
                attempt.fail("no_focus")
                return
            }
            val id = req.epoch + 1
            app.start(Lab.target, req.control, { started ->
                val token = if (started.isSuccess && current()) app.preparedGrant(id, req.control) else null
                if (token == null || !attempt.grant(token)) {
                    if (started.isSuccess) app.stopIfCurrent(id)
                    attempt.fail(if (started.isFailure) "start_failed" else "session_changed")
                    return@start
                }
                // Only the local read approval button opens the approved target. Control launches via MCP.
                if (!req.control) {
                    preparedRead = id
                    runCatching { app.launchPreparedTarget(activity, id) }
                }
            }, idle = req.epoch)
        }

        fun prompt(number: String?, extended: Boolean = false,
                   openTarget: ((MainActivity, String) -> Boolean)? = null): Bundle {
            require(openTarget == null || number != null)
            if (!busy.compareAndSet(false, true)) return denied("busy")
            val activity = foreground
            if (activity == null) {
                if (number == null) record("no_foreground")
                busy.set(false)
                return denied("no_foreground")
            }
            val attempt = ApprovalAttempt(SystemClock::elapsedRealtime, extended && number == null) {
                if (number == null) record(it)
            }
            val main = Handler(Looper.getMainLooper())
            var prompt: AlertDialog? = null
            main.post {
                if (!attempt.active()) return@post
                val app = activity.application as ControlApplication
                val state = app.status(true)
                val token = state.token
                val req = if (number == null) activity.preparation.take() else null
                val problem = when {
                    foreground !== activity -> "no_foreground"
                    !ControlService.connected -> "accessibility"
                    !ControlService.ready() -> "locked"
                    !activity.hasWindowFocus() -> "no_focus"
                    state.funnel == true -> "public_mode"
                    req == null && token == null -> "no_session"
                    req != null && !activity.preparation.valid(req, app.idleEpoch()) -> "preparation_invalid"
                    else -> null
                }
                if (problem != null) {
                    attempt.fail(problem)
                    return@post
                }
                val scope = if (req != null) {
                    if (req.control) "화면 읽기 및 제어" else "화면 읽기만"
                } else app.scopeSummary(state.control)
                val target = if (req != null) Lab.target else state.target
                val title = if (req == null) "컴퓨터 연결을 승인할까요?" else "USB 세션을 시작할까요?"
                val confirm = when (req?.control) {
                    true -> "제어 승인"
                    false -> "읽기 승인 및 열기"
                    null -> if (openTarget == null) "연결 승인" else "승인하고 앱 열기"
                }
                var starting = false
                val hint = if (number == null) "직접 Codex에서 요청한 경우에만 승인하세요. 디버깅 컴퓨터의 프로그램은 식별할 수 없습니다."
                    else "사설망 연결 번호  $number\n요청한 컴퓨터의 번호와 같은 경우에만 승인하세요."
                val launchHint = if (openTarget == null) "" else "\n승인하면 선택한 앱이 열립니다. 이미지와 동작은 기존 확인 범위를 유지합니다."
                val box = AlertDialog.Builder(activity, CoredoitStyle.THEME)
                    .setTitle(title)
                    .setMessage(CoredoitStyle.emphasize("대상 앱  $target\n권한  $scope$launchHint\n\n$hint\n최대 10분 · 세션 중지 시 연결이 종료됩니다.", number ?: ""))
                    .setNegativeButton("거절") { _, _ -> attempt.fail("declined") }
                    .setPositiveButton(confirm) { _, _ ->
                        if (prompt?.window?.decorView?.hasWindowFocus() != true) {
                            attempt.fail("no_focus")
                            return@setPositiveButton
                        }
                        attempt.focused()
                        if (req != null) {
                            starting = true
                            startPrepared(activity, req, attempt)
                            return@setPositiveButton
                        }
                        val now = app.status(true)
                        if (token != null && foreground === activity && now.token == token && now.funnel != true &&
                            now.target == state.target && now.control == state.control &&
                            ControlService.ready()) {
                            if (openTarget == null) attempt.grant(token)
                            else attempt.approveAndOpen(token) { openTarget(activity, token) }
                        } else attempt.fail("session_changed")
                    }.create()
                prompt = box
                dialog = box
                box.setOnDismissListener {
                    if (dialog === box) dialog = null
                    if (!starting) attempt.fail(if (foreground === activity) "dismissed" else "foreground_lost")
                }
                box.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                try {
                    box.show()
                    CoredoitStyle.apply(box)
                    CoredoitStyle.announce(box)
                    box.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
                    attempt.shown()
                    val decor = box.window!!.decorView
                    decor.viewTreeObserver.addOnWindowFocusChangeListener { focused ->
                        if (focused) attempt.focused()
                    }
                    if (decor.hasWindowFocus()) attempt.focused()
                    if (req != null) {
                        val countdown = object : Runnable {
                            override fun run() {
                                if (!box.isShowing) return
                                val left = attempt.remainingSeconds()
                                if (left == 0L) return
                                box.setTitle("$title · ${left}초")
                                main.postDelayed(this, 1000)
                            }
                        }
                        countdown.run()
                    }
                } catch (_: WindowManager.BadTokenException) {
                    attempt.fail("display_failed")
                }
            }
            return try {
                val value = attempt.await() ?: return denied(attempt.state)
                Bundle().apply { putString("grant", value) }
            } finally {
                attempt.fail("interrupted")
                main.post {
                    prompt?.dismiss()
                    busy.set(false)
                }
            }
        }
    }

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}
