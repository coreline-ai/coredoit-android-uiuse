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
import com.coredoit.coredoit_android_use.session.approvalAnswer
import com.coredoit.coredoit_android_use.session.minutesLeft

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

        /** [remember] is the asking computer's own name, offered but never preselected; [room] is false when the list is full. */
        fun prompt(number: String?, extended: Boolean = false,
                   openTarget: ((MainActivity, String) -> Boolean)? = null,
                   remember: String? = null, room: Boolean = false): Bundle {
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
            var remembered = false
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
                val apps = if (req != null) emptyList() else app.sessionApps()
                val title = if (req == null) "컴퓨터 연결을 승인할까요?" else "USB 세션을 시작할까요?"
                val confirm = when (req?.control) {
                    true -> "제어 승인"
                    false -> "읽기 승인 및 열기"
                    null -> if (openTarget == null) "연결 승인" else "승인하고 앱 열기"
                }
                var starting = false
                val memory = if (remember == null) null else CoredoitStyle.checkbox(activity).apply {
                    text = if (room) "이 컴퓨터 기억하기 · $remember\n다음부터 직접 시작한 세션에 번호 확인 없이 연결됩니다. 30일 동안 쓰지 않으면 끝나고, 언제든 지울 수 있습니다."
                        else "이미 컴퓨터 ${com.coredoit.coredoit_android_use.session.TrustedClients.LIMIT}대를 기억하고 있습니다. 목록에서 하나를 지우면 기억할 수 있습니다."
                    isEnabled = room
                    isChecked = false
                }
                val opens = if (openTarget == null) "" else "\n승인하면 이 앱이 바로 열립니다."
                val panel = ApprovalPanel(activity, number?.let { ApprovalPanel.number(activity, it) }, listOfNotNull(
                    if (number != null) null else "" to "직접 Codex에서 요청한 경우에만 승인하세요. 디버깅 컴퓨터의 프로그램은 식별할 수 없습니다.",
                    "사용할 앱" to android.text.TextUtils.concat(
                        ApprovalPanel.app(apps.firstOrNull { it.second == target }?.first ?: target.orEmpty(), target.orEmpty()), opens),
                    apps.filter { it.second != target }.takeIf { it.isNotEmpty() }?.let { others ->
                        "전환할 수 있는 앱" to others.joinToString(" · ") { it.first }
                    },
                    "할 수 있는 일" to scope,
                    "시간" to (if (req != null) "최대 10분" else "약 ${minutesLeft(app.sessionMs())}분 남음") +
                        " · 세션 중지를 누르거나 화면을 끄면 바로 끝납니다.",
                ), memory)
                val box = AlertDialog.Builder(activity, CoredoitStyle.THEME)
                    .setView(panel)
                    .setTitle(title)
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
                        remembered = memory?.isChecked == true && room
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
                    panel.yieldTo(box)
                    CoredoitStyle.announce(box)
                    box.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
                    attempt.shown()
                    val decor = box.window!!.decorView
                    decor.viewTreeObserver.addOnWindowFocusChangeListener { focused ->
                        if (focused) attempt.focused()
                    }
                    if (decor.hasWindowFocus()) attempt.focused()
                    val approve = box.getButton(AlertDialog.BUTTON_POSITIVE)
                    val countdown = object : Runnable {
                        override fun run() {
                            if (!box.isShowing) return
                            val left = attempt.remainingSeconds()
                            if (left == 0L) return
                            approve.text = "$confirm (${left}초)"
                            main.postDelayed(this, 1000)
                        }
                    }
                    countdown.run()
                } catch (_: WindowManager.BadTokenException) {
                    attempt.fail("display_failed")
                }
            }
            return try {
                val value = attempt.await() ?: return denied(attempt.state)
                Bundle().apply {
                    for ((key, given) in approvalAnswer(value, if (remember == null) null else remembered))
                        if (given is Boolean) putBoolean(key, given) else putString(key, given as String)
                }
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
