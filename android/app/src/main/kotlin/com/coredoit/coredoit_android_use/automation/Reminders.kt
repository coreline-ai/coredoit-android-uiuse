package com.coredoit.coredoit_android_use.automation

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.*
import com.coredoit.coredoit_android_use.MainActivity
import java.time.Duration
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.TimeUnit

object Reminders {
    private const val KEY = "local-task-reminder"
    private const val NOTICE = 104
    private fun prefs(c: Context) = c.getSharedPreferences(KEY, Context.MODE_PRIVATE)

    internal fun next(now: ZonedDateTime, hour: Int, minute: Int, days: Set<Int>): ZonedDateTime {
        require(hour in 0..23 && minute in 0..59 && days.isNotEmpty() && days.all { it in 1..7 })
        return (0L..7L).map {
            now.toLocalDate().plusDays(it).atTime(hour, minute).atZone(now.zone)
        }.first { it.dayOfWeek.value in days && it.isAfter(now) }
    }

    @Synchronized fun schedule(context: Context, name: String, hour: Int, minute: Int, days: Set<Int>) {
        require(name.isNotBlank() && name.length <= 80 && name.none(Char::isISOControl))
        val now = ZonedDateTime.now()
        val due = next(now, hour, minute, days)
        val token = UUID.randomUUID().toString()
        val data = Data.Builder().putString("name", name).putString("token", token)
            .putString("zone", now.zone.id).putIntArray("days", days.toIntArray())
            .putInt("hour", hour).putInt("minute", minute).build()
        check(prefs(context).edit().putString("active", token).commit())
        enqueue(context, data, due, ExistingWorkPolicy.REPLACE)
    }

    private fun enqueue(c: Context, data: Data, due: ZonedDateTime, policy: ExistingWorkPolicy) {
        val input = Data.Builder().putAll(data).putLong("due", due.toInstant().toEpochMilli()).build()
        val work = OneTimeWorkRequest.Builder(ReminderWorker::class.java).setInputData(input)
            .setInitialDelay(Duration.between(ZonedDateTime.now(), due).toMillis().coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(c).enqueueUniqueWork(KEY, policy, work)
    }

    @Synchronized fun cancel(context: Context) {
        check(prefs(context).edit().clear().commit())
        WorkManager.getInstance(context).cancelUniqueWork(KEY)
        context.getSystemService(NotificationManager::class.java).cancel(NOTICE)
    }

    @Synchronized internal fun deliver(c: Context, data: Data) {
        val token = data.getString("token") ?: return
        val state = prefs(c)
        if (state.getString("active", null) != token) return
        val due = data.getLong("due", 0)
        if (state.getString("handled", null) == "$token:$due") return
        val now = ZonedDateTime.now()
        val next = next(now, data.getInt("hour", -1), data.getInt("minute", -1),
            data.getIntArray("days")!!.toSet())
        if (now.toInstant().toEpochMilli() < due && now.zone.id == data.getString("zone")) {
            enqueue(c, data, next, ExistingWorkPolicy.APPEND_OR_REPLACE)
            return
        }
        check(state.edit().putString("handled", "$token:$due").commit())
        val updated = Data.Builder().putAll(data).putString("zone", now.zone.id).build()
        enqueue(c, updated, next, ExistingWorkPolicy.APPEND_OR_REPLACE)
        if (now.zone.id != data.getString("zone") || now.toInstant().toEpochMilli() - due !in 0L..900_000L) return
        val manager = c.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(KEY, "작업 예약", NotificationManager.IMPORTANCE_DEFAULT))
        if (!manager.areNotificationsEnabled() || (Build.VERSION.SDK_INT >= 33 &&
            c.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != 0)) return
        val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(c, KEY).setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(data.getString("name")).setContentText("관리 앱에서 새 세션을 승인하세요.")
            .setContentIntent(open).setVisibility(Notification.VISIBILITY_SECRET).setAutoCancel(true).build()
        try { manager.notify(NOTICE, note) } catch (_: SecurityException) { /* Permission revoked. */ }
    }
}

class ReminderWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        if (!isStopped) Reminders.deliver(applicationContext, inputData)
        return Result.success()
    }
}
