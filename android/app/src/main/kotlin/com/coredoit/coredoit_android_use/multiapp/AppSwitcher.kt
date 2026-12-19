package com.coredoit.coredoit_android_use.multiapp

import java.util.concurrent.atomic.AtomicBoolean

/** One per grant. Call on a worker thread; discard the grant on failed transition. */
class AppSwitcher internal constructor(
    allowed: Set<String>,
    initial: String,
    private val now: () -> Long,
    private val sleep: (Long) -> Unit
) {
    constructor(allowed: Set<String>, initial: String) :
        this(allowed, initial, { System.nanoTime() / 1_000_000L }, Thread::sleep)

    private val apps = allowed.toSet()
    private val busy = AtomicBoolean()
    private var current = initial

    init {
        require(apps.size in 1..4 && apps.none(String::isBlank) && initial in apps)
    }

    fun switchTo(
        target: String,
        valid: () -> Boolean,
        launch: () -> Boolean,
        foreground: () -> String?
    ): Boolean {
        if (!busy.compareAndSet(false, true)) return false
        try {
            if (target !in apps || target == current) return false
            val start = now()
            fun live() = !Thread.currentThread().isInterrupted && valid() &&
                now() - start in 0L until 5_000L
            if (!live() || !launch()) return false
            var seenAt: Long? = null
            while (live()) {
                val top = foreground()
                if (!live()) return false
                when (top) {
                    target -> {
                        val first = seenAt
                        if (first == null) seenAt = now()
                        else if (now() - first >= 100L && live()) {
                            current = target
                            return true
                        }
                    }
                    null, current, "com.coredoit.coredoit_android_use" -> {
                        if (seenAt != null) return false
                    }
                    else -> return false
                }
                sleep(50L)
            }
            return false
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        } catch (_: Exception) {
            return false
        } finally {
            busy.set(false)
        }
    }
}
