package com.coredoit.coredoit_android_use.session

/**
 * The app an approved connection may open: the one named in the prompt. After an app switch that is
 * another app the user allowed for this full-control session, never one outside it.
 */
internal fun opensOnApproval(app: String, selected: String?, control: Boolean, allowed: Set<String>) =
    app == selected || (control && selected != null && app in allowed)

/** An opt-in, process-local rendezvous. Waiting never authorizes an MCP request. */
internal class PrivateWindow(val target: String, val control: Boolean, val workflow: Boolean = false,
                             val minutes: Int = if (workflow) 10 else 30,
                             val scroll: Boolean = false, val launchOnly: Boolean = false, private val clock: () -> Long) {
    init {
        require(when {
            launchOnly -> !control && !workflow && !scroll && minutes == 10
            workflow -> minutes == 10 && !scroll
            control -> minutes == 30 && !scroll
            else -> minutes in setOf(30, 60, 120)
        })
    }
    private val lifetime = minutes * 60_000L
    private val started = clock()
    private val grants = SessionManager({ it == target }, clock)
    // Only a separate, explicit read-only standby consent can outlive one task.
    private var reader: String? = null
    private var closed = false
    private var generation = 0L

    @Synchronized fun open(): Boolean {
        if (clock() - started !in 0L until lifetime) close()
        return !closed
    }

    @Synchronized fun revoke() { generation++; reader = null; grants.stop() }

    @Synchronized fun close() {
        reader = null
        closed = true
        grants.stop()
    }

    @Synchronized fun endBatch(expected: Long): Boolean {
        if (current() != expected) return false
        close()
        return true
    }

    @Synchronized fun revision() = generation

    // Called only from the focused, explicit approve-and-open button. Retire the
    // previous reader BEFORE exposing the target. A renewal never calls this.
    fun prepareOpen(expected: Long, launch: () -> Unit): Long? {
        val ticket = synchronized(this) {
            if (launchOnly || control || workflow || !open() || generation != expected) return null
            revoke()
            generation
        }
        // Do not hold the authorization lock across an Android activity launch.
        try {
            launch()
        } catch (_: RuntimeException) {
            return null
        }
        return synchronized(this) { ticket.takeIf { open() && generation == ticket } }
    }

    @Synchronized fun approve(expected: Long = revision(), repeatRead: Boolean = false): String? {
        if (!open() || expected != generation) return null
        if (repeatRead && (launchOnly || workflow || control)) return null
        grants.start(target, control)
        reader = grants.token.takeIf { repeatRead }
        generation++
        return grants.token
    }

    @Synchronized fun current(): Long? =
        if (open() && grants.active) generation else null

    @Synchronized fun standbyMs() = if (open()) (lifetime - (clock()-started)).coerceAtLeast(0) else 0L

    @Synchronized fun remainingMs() = if (!open()) 0L else minOf(grants.remainingMs(),
        lifetime - (clock()-started)).coerceAtLeast(0)

    @Synchronized fun repeatAllowed() = open() && reader != null

    private fun sameReader(header: String?): Boolean {
        val key = reader ?: return false
        return header != null && java.security.MessageDigest.isEqual(
            header.toByteArray(), "Bearer $key".toByteArray())
    }

    @Synchronized fun beginRead(header: String?): Boolean {
        if (!open() || launchOnly || control || workflow || !sameReader(header)) return false
        if (!grants.active) {
            grants.start(target,false)
            generation++
        }
        return true
    }

    @Synchronized fun authorize(header: String?) = open() && grants.active &&
        if (reader == null) grants.authorize(header) else sameReader(header)
}
