package com.coredoit.coredoit_android_use

import android.app.NotificationManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.coredoit.coredoit_android_use.automation.Reminders
import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.localai.LocalModel
import org.junit.*
import java.time.ZonedDateTime

class P11ProbeTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext

    @Before fun onlyP11() {
        Assume.assumeTrue(android.os.Build.MODEL == "Lenovo TB-J606F" &&
            InstrumentationRegistry.getArguments().getString("p11") == "fixture")
    }

    @Test fun reminder() {
        val nm = context.getSystemService(NotificationManager::class.java)!!
        check(nm.areNotificationsEnabled())
        check(!context.getSharedPreferences("local-task-reminder", 0).contains("active"))
        fun visible() = nm.activeNotifications.any { it.id == 104 }
        check(!visible())
        val due = ZonedDateTime.now().plusSeconds(70)
        try {
            Reminders.schedule(context, "Coredoit QA", due.hour, due.minute, setOf(due.dayOfWeek.value))
            val deadline = SystemClock.elapsedRealtime() + 115000
            while (!visible() && SystemClock.elapsedRealtime() < deadline) Thread.sleep(500)
            check(visible()) { "No notification" }
        } finally {
            Reminders.cancel(context)
        }
        Thread.sleep(500)
        check(!visible())
    }

    @Test fun model() {
        val start = SystemClock.elapsedRealtime()
        val nodes = listOf("Cancel", "Search", "Help").mapIndexed { i, title ->
            Node("n$i", title, "", listOf("click"), "", "")
        }
        val snap = Snapshot("qa", Screen("com.coredoit.fixture",1,1,nodes,false))
        val result = LocalModel.propose(context, "Click Search", snap, emptyList()) { true }
        inst.sendStatus(0, android.os.Bundle().apply { putLong("elapsedMs", SystemClock.elapsedRealtime()-start) })
        check(result.action == "click" && result.nodeId == "n1") { "Unexpected action" }
    }
}
