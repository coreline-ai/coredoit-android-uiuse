package com.coredoit.coredoit_android_use.advanced

import com.coredoit.coredoit_android_use.PrivateWorkflow
import com.coredoit.coredoit_android_use.multiapp.AppSwitcher
import org.junit.Assert.*
import org.junit.Test

class WorkflowTest {
    private val apps = PrivateWorkflow.apps.toSet()
    @Test fun onlySwitch() {
        assertEquals(4, apps.size)
        assertThrows(IllegalArgumentException::class.java) { Grant(apps, setOf(Feature.OCR), 10) }
        assertThrows(IllegalArgumentException::class.java) { Grant(apps + "other", setOf(Feature.SWITCH), 10) }
        val grant = Grant(apps, setOf(Feature.SWITCH), 10)
        assertFalse(grant.allows(grant, Feature.SWITCH, "other", 1))
        assertFalse(grant.allows(grant, Feature.SWITCH, apps.first(), 10))
    }
    @Test fun switchAcrossFour() {
        var time = 0L
        val switch = AppSwitcher(apps, apps.first(), { time }, { time += it })
        for (app in apps.drop(1)) assertEquals(AppSwitcher.Result.ARRIVED, switch.switchTo(app, { true }, { true }, { app }))
    }
}
