package com.coredoit.coredoit_android_use.session

import com.coredoit.coredoit_android_use.bridge.AppEntry

class InventoryGrant(private val clock: () -> Long) {
    private data class Grant(val owner: String, val start: Long, val apps: List<AppEntry>)
    private var pending: Grant? = null

    @Synchronized fun clear() { pending = null }

    @Synchronized fun allow(owner: String, apps: List<AppEntry>) {
        pending = Grant(owner, clock(), apps.filterNot { it.protectedApp || it.fixed })
    }

    @Synchronized fun take(owner: String?): List<AppEntry> {
        val grant = pending ?: return emptyList()
        pending = null
        return if (owner == grant.owner && clock() - grant.start in 0L until 60000L)
            grant.apps else emptyList()
    }
}
