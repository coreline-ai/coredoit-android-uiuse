package com.coredoit.coredoit_android_use.automation

/** Scope to one live grant. Failed or ambiguous deliveries must never be replayed. */
class TaskRunner {
    private val seen = mutableSetOf<String>()
    private var busy = false

    fun run(id: String, count: Int, valid: () -> Boolean, step: () -> Boolean): Boolean {
        if (id.isBlank() || id.length > 128 || count !in 1..10) return false
        synchronized(this) {
            if (busy || !seen.add(id)) return false
            busy = true
        }
        fun live() = !Thread.currentThread().isInterrupted && valid()
        try {
            repeat(count) {
                if (!live() || !step()) return false
            }
            return live()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        } catch (_: Exception) {
            return false
        } finally {
            synchronized(this) { busy = false }
        }
    }
}
