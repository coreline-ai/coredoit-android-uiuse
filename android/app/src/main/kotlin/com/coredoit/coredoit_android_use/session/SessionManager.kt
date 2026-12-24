package com.coredoit.coredoit_android_use.session

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Process-local grant. Supply a monotonic clock in milliseconds including sleep. */
class SessionManager(
    private val permitted: (String) -> Boolean,
    private val clock: () -> Long,
) {
    private class Grant(val target: String, val token: String, val control: Boolean, val started: Long, val lifetime: Long)

    private val random = SecureRandom()
    private var grant: Grant? = null

    /** Told the target when a grant starts and null when one is stopped (display only). */
    @Volatile var onChange: ((String?) -> Unit)? = null

    /** [minutes] is the owner's choice when starting; nothing can extend it afterwards. */
    @Synchronized
    fun start(target: String, control: Boolean, minutes: Int = DEFAULT_MINUTES) {
        grant = null
        require(minutes in MINUTES) { "Session length not offered" }
        require(target.isNotBlank() && permitted(target)) { "Target not permitted" }
        val bytes = ByteArray(16).also(random::nextBytes)
        grant = Grant(target, Base64.getUrlEncoder().withoutPadding().encodeToString(bytes), control, clock(), minutes * 60_000L)
        onChange?.invoke(target)
    }

    @Synchronized
    fun stop() {
        val had = grant != null
        grant = null
        if (had) onChange?.invoke(null)
    }

    @Synchronized
    private fun current(): Grant? {
        val session = grant ?: return null
        if (clock() - session.started !in 0L until session.lifetime) {
            grant = null
            return null
        }
        return session
    }

    @Synchronized fun remainingMs(): Long = current()?.let {
        (it.lifetime - (clock() - it.started)).coerceIn(0, it.lifetime)
    } ?: 0

    /** The whole length of the running session. */
    val totalMs: Long get() = current()?.lifetime ?: 0

    val target: String? get() = current()?.target
    val active: Boolean get() = current() != null
    val control: Boolean get() = current()?.control == true
    val token: String? get() = current()?.token

    @Synchronized
    fun authorize(header: String?): Boolean {
        val expected = current()?.token ?: return false
        if (header == null || !header.startsWith("Bearer ", ignoreCase = true)) return false
        return MessageDigest.isEqual(expected.toByteArray(), header.substring(7).toByteArray())
    }

    companion object {
        const val DEFAULT_MINUTES = 10
        /** The only lengths a session can have. 30 is the most: the screen stays on and unlocked all that time. */
        val MINUTES = setOf(DEFAULT_MINUTES, 20, 30)
    }
}
