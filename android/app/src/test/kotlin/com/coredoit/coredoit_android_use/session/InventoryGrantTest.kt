package com.coredoit.coredoit_android_use.session

import com.coredoit.coredoit_android_use.bridge.AppEntry
import org.junit.Assert.*
import org.junit.Test

class InventoryGrantTest {
    private var now = 0L
    private val grant = InventoryGrant { now }
    private val apps = listOf(AppEntry("allowed","A",false,false),
        AppEntry("fixed","B",false,true), AppEntry("protected","C",true,false))

    @Test fun onlyOnce() {
        grant.allow("one", apps)
        assertEquals(listOf(apps.first()), grant.take("one"))
        assertTrue(grant.take("one").isEmpty())
    }

    @Test fun revokedOrChangedOwner() {
        grant.allow("one", apps)
        assertTrue(grant.take("two").isEmpty())
        grant.allow("one", apps)
        grant.clear()
        assertTrue(grant.take("one").isEmpty())
    }

    @Test fun expired() {
        grant.allow("one", apps)
        now = 60000
        assertTrue(grant.take("one").isEmpty())
    }
}
