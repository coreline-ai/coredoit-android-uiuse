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

class UsbApprovalProvider : ContentProvider() {
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        check(Binder.getCallingUid() == 2000) // Android shell
        val denied = Bundle.EMPTY
        if (method != "approve" || Looper.myLooper() == Looper.getMainLooper()) return denied
        return prompt(null)
    }

    companion object {
        @Volatile internal var foreground: MainActivity? = null
        internal var dialog: AlertDialog? = null
        private val busy = AtomicBoolean()

        fun prompt(number: String?): Bundle {
            val denied = Bundle.EMPTY
            val activity = foreground ?: return denied
            if (!busy.compareAndSet(false, true)) return denied
            val result = CompletableFuture<String?>()
            val main = Handler(Looper.getMainLooper())
            val deadline = SystemClock.elapsedRealtime() + 30000
            var prompt: AlertDialog? = null
            main.post {
                val app = activity.application as ControlApplication
                val state = app.status(true)
                val token = state.token
                if (foreground !== activity || !activity.hasWindowFocus() || token == null ||
                    state.funnel == true || result.isDone || SystemClock.elapsedRealtime() >= deadline) {
                    result.complete(null)
                    return@post
                }
                val scope = if (state.control) "화면 읽기 및 제어" else "화면 읽기만"
                val hint = if (number == null) "직접 Codex에서 요청한 경우에만 승인하세요. 디버깅 컴퓨터의 프로그램은 식별할 수 없습니다."
                    else "사설망 연결 번호  $number\n요청한 컴퓨터의 번호와 같은 경우에만 승인하세요."
                val box = AlertDialog.Builder(activity)
                    .setTitle("컴퓨터 연결을 승인할까요?")
                    .setMessage("대상 앱  ${state.target}\n권한  $scope\n\n$hint\n세션 중지 시 연결이 종료됩니다.")
                    .setNegativeButton("거절", null)
                    .setPositiveButton("연결 승인") { _, _ ->
                        val now = app.status(true)
                        if (foreground === activity && now.token == token && now.funnel != true &&
                            now.target == state.target && now.control == state.control &&
                            SystemClock.elapsedRealtime() < deadline) result.complete(token)
                    }.create()
                prompt = box
                dialog = box
                box.setOnDismissListener {
                    if (dialog === box) dialog = null
                    result.complete(null)
                }
                box.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                box.show()
                box.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
            }
            return try {
                val value = result.get(30, TimeUnit.SECONDS) ?: return denied
                Bundle().apply { putString("grant", value) }
            } catch (_: TimeoutException) {
                denied
            } finally {
                result.complete(null)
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
