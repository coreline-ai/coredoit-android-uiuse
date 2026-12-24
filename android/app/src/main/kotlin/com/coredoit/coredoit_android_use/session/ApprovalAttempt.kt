package com.coredoit.coredoit_android_use.session

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * What an approved dialog answers with. The USB bridge accepts a grant and nothing beside it, so
 * [remembered] is part of the answer only when the dialog asked about it.
 */
internal fun approvalAnswer(grant: String, remembered: Boolean?): Map<String, Any> =
    if (remembered == null) mapOf("grant" to grant) else mapOf("grant" to grant, "remember" to remembered)

/** A single dialog. Only the original caller can await a grant; diagnostics contain no token. */
internal class ApprovalAttempt(
    private val clock: () -> Long,
    extended: Boolean = false,
    private val report: (String) -> Unit,
) {
    private val result = CompletableFuture<String?>()
    private var deadline = clock() + if (extended) 45_000 else 30_000
    var state = "requested"
        private set

    init { report(state) }

    @Synchronized fun remainingSeconds(): Long =
        if (state == "starting" || !active()) 0 else (deadline - clock() + 999).coerceAtLeast(0) / 1000

    private fun update(code: String) {
        state = code
        report(code)
    }

    @Synchronized fun fail(code: String) {
        if (result.isDone) return
        update(code)
        result.complete(null)
    }

    @Synchronized fun active(): Boolean {
        if (!result.isDone && clock() >= deadline) fail(when (state) {
            "starting" -> "start_timeout"
            "waiting" -> "approval_timeout"
            "shown" -> "focus_timeout"
            else -> "display_timeout"
        })
        return !result.isDone
    }

    @Synchronized fun shown() {
        if (active() && state == "requested") update("shown")
    }

    @Synchronized fun focused() {
        if (active() && state == "shown") update("waiting")
    }

    /** The user must approve within 30s. Only server startup gets a separate allowance. */
    @Synchronized fun beginStart(): Boolean {
        if (!active() || state != "waiting") return false
        deadline = clock() + 4_000
        update("starting")
        return true
    }

    /** Called only from the focused local approval button, never by an MCP command. */
    fun approveAndOpen(value: String, launch: () -> Boolean) {
        if (!beginStart()) {
            fail("not_ready")
            return
        }
        val opened = try { launch() } catch (_: RuntimeException) { false }
        if (opened) grant(value) else fail("launch_failed")
    }

    @Synchronized fun grant(value: String): Boolean {
        if (!active() || state !in setOf("waiting", "starting")) return false
        update("granted")
        return result.complete(value)
    }

    fun await(): String? {
        while (true) {
            val remaining = synchronized(this) {
                if (!active()) return result.getNow(null)
                (deadline - clock()).coerceAtLeast(1)
            }
            try {
                return result.get(remaining, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // The button may have switched the deadline while this thread was waiting.
            }
        }
    }
}
