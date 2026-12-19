package com.coredoit.coredoit_android_use.session

/** An opt-in, process-local rendezvous. Waiting never authorizes an MCP request. */
internal class PrivateWindow(val target: String, val control: Boolean, val workflow: Boolean = false, private val clock: () -> Long) {
    private val started = clock()
    private val grants = SessionManager({ it == target }, clock)
    private var closed = false
    private var generation = 0L

    @Synchronized fun open(): Boolean {
        val lifetime = if (workflow) 600_000L else 1_800_000L
        if (clock() - started !in 0L until lifetime) close()
        return !closed
    }

    @Synchronized fun revoke() { generation++; grants.stop() }

    @Synchronized fun close() {
        closed = true
        grants.stop()
    }

    @Synchronized fun revision() = generation

    @Synchronized fun approve(expected: Long = revision()): String? {
        if (!open() || expected != generation) return null
        grants.start(target, control)
        generation++
        return grants.token
    }

    @Synchronized fun current(): Long? =
        if (open() && grants.active) generation else null

    @Synchronized fun authorize(header: String?) = open() && grants.authorize(header)
}
