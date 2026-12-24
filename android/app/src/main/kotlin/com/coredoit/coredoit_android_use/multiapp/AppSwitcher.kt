package com.coredoit.coredoit_android_use.multiapp

import java.util.concurrent.atomic.AtomicBoolean

/** One per grant. Call on a worker thread; discard the grant when a switch [Result.FAILED]. */
class AppSwitcher internal constructor(
    allowed: Set<String>,
    initial: String,
    private val now: () -> Long,
    private val sleep: (Long) -> Unit
) {
    constructor(allowed: Set<String>, initial: String) :
        this(allowed, initial, { System.nanoTime() / 1_000_000L }, Thread::sleep)

    /**
     * [LATE]: launched and still permitted, but only what was in front before, or nothing, was seen in time.
     * The current app has not changed. Any other app in front is [FAILED].
     */
    enum class Result { ARRIVED, LATE, FAILED }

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
    ): Result {
        if (!busy.compareAndSet(false, true)) return Result.FAILED
        var launched = false
        try {
            if (target !in apps || target == current) return Result.FAILED
            val start = now()
            fun live() = valid() && now() - start in 0L until 5_000L
            // What is in front now stays there for a moment after the launch: this app, the last target or a home screen.
            val before = foreground()
            if (!live() || !launch()) return Result.FAILED
            launched = true
            var seenAt: Long? = null
            while (live()) {
                val top = foreground()
                if (!live()) break
                when (top) {
                    target -> {
                        val first = seenAt
                        if (first == null) seenAt = now()
                        else if (now() - first >= 100L && live()) {
                            current = target
                            return Result.ARRIVED
                        }
                    }
                    null, current, before, "com.coredoit.coredoit_android_use" -> seenAt = null
                    else -> return Result.FAILED
                }
                sleep(50L)
            }
            return if (valid()) Result.LATE else Result.FAILED
        } catch (_: InterruptedException) {
            // The caller no longer waits; that says nothing against the app.
            Thread.currentThread().interrupt()
            return if (launched) Result.LATE else Result.FAILED
        } catch (_: Exception) {
            return Result.FAILED
        } finally {
            busy.set(false)
        }
    }
}
