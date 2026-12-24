package com.coredoit.coredoit_android_use

import android.accessibilityservice.AccessibilityService
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.coredoit.coredoit_android_use.access.ControlService
import com.coredoit.coredoit_android_use.session.SessionEnd
import com.coredoit.coredoit_android_use.session.endNotice

/**
 * While a session lets an AI use an app, an ongoing notification says so, counts down the time left
 * and offers "세션 중지". One minute before the end and when a session ends by itself it says so once,
 * without covering the screen. Display only: it never grants or extends anything.
 * Without notification permission nothing is shown.
 */
internal class SessionNotice(private val app: Application) {
    private val manager get() = app.getSystemService(NotificationManager::class.java)

    private fun open() = PendingIntent.getActivity(app, OPEN,
        Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
        PendingIntent.FLAG_IMMUTABLE)

    fun show(label: String, remainingMs: Long, paused: Boolean = false) {
        val manager = manager ?: return
        if (!manager.areNotificationsEnabled() || remainingMs <= 0) return
        cancel(ended = true)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "AI 조작 세션", NotificationManager.IMPORTANCE_LOW))
        fun send(code: Int, action: String) = PendingIntent.getBroadcast(app, code,
            Intent(app, SessionStopReceiver::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val hold = if (paused) Notification.Action.Builder(null, "이어서 하기", send(GO_ON, SessionStopReceiver.GO_ON))
            else Notification.Action.Builder(null, "잠시 멈춤", send(HOLD, SessionStopReceiver.HOLD))
        val note = Notification.Builder(app, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(if (paused) "AI 조작 잠시 멈춤 · $label" else "AI 조작 세션 진행 중 · $label")
            .setContentText(if (paused) "AI가 화면을 보거나 누를 수 없습니다. 남은 시간은 계속 줄어듭니다."
                else "남은 시간이 끝나거나 화면을 끄면 종료됩니다.")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setWhen(System.currentTimeMillis() + remainingMs)
            .setTimeoutAfter(remainingMs)
            .setContentIntent(open())
            .addAction(hold.build())
            .addAction(Notification.Action.Builder(null, "세션 중지", send(STOP, SessionStopReceiver.STOP)).build())
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
        runCatching { manager.notify(ID, note) }
    }

    /** Takes the running notices away. How the last session ended stays until the owner has seen it or starts again. */
    fun cancel(ended: Boolean = false) {
        runCatching {
            manager?.cancel(ID)
            manager?.cancel(LAST)
            if (ended) manager?.cancel(END)
        }
    }

    fun lastMinute(label: String) = event(LAST, "1분 뒤 세션이 끝납니다 · $label", "계속하려면 끝난 뒤 앱에서 다시 시작하세요.", 60_000)

    fun ended(reason: SessionEnd.Reason, label: String, minutes: Int) {
        val (title, text) = endNotice(reason, minutes) ?: return
        event(END, "$label · $title", text, 0)
    }

    /** Default importance: a sound and a status bar icon, never a banner over the app the AI is using. */
    private fun event(id: Int, title: String, text: String, timeoutMs: Long) {
        val manager = manager ?: return
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(NotificationChannel(EVENTS, "세션 종료 알림", NotificationManager.IMPORTANCE_DEFAULT))
        val note = Notification.Builder(app, EVENTS)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(open())
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .apply { if (timeoutMs > 0) setTimeoutAfter(timeoutMs) }
            .build()
        runCatching { manager.notify(id, note) }
    }

    private companion object {
        const val CHANNEL = "session"
        const val EVENTS = "session-end"
        const val ID = 106
        const val LAST = 107
        const val END = 108
        const val STOP = 1
        const val OPEN = 2
        const val HOLD = 3
        const val GO_ON = 4
    }
}

/** Not exported: only this app's own notification can stop, hold or go on with the session. None of them adds access. */
class SessionStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? ControlApplication ?: return
        when (intent.action) {
            HOLD -> app.pause(true)
            GO_ON -> {
                app.pause(false)
                // The AI cannot read through the open panel. Before Android 12 the owner closes it.
                if (Build.VERSION.SDK_INT >= 31) ControlService.instance?.performGlobalAction(
                    AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            }
            else -> app.stop()
        }
    }

    internal companion object {
        const val STOP = "stop"
        const val HOLD = "hold"
        const val GO_ON = "go_on"
    }
}
