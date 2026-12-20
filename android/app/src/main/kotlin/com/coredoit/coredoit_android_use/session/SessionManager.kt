package com.coredoit.coredoit_android_use.session

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Process-local grant. Supply a monotonic clock in milliseconds including sleep. */
class SessionManager(
    private val permitted: (String) -> Boolean,
    private val clock: () -> Long,
) {
    private class Grant(val target: String, val token: String, val control: Boolean, val started: Long)

    private val random = SecureRandom()
    private var grant: Grant? = null

    @Synchronized
    fun start(target: String, control: Boolean) {
        grant = null
        require(target.isNotBlank() && permitted(target)) { "Target not permitted" }
        val bytes = ByteArray(16).also(random::nextBytes)
        grant = Grant(target, Base64.getUrlEncoder().withoutPadding().encodeToString(bytes), control, clock())
    }

    @Synchronized
    fun stop() {
        grant = null
    }

    @Synchronized
    private fun current(): Grant? {
        val session = grant ?: return null
        if (clock() - session.started !in 0L until 600_000L) {
            grant = null
            return null
        }
        return session
    }

    @Synchronized fun remainingMs(): Long = current()?.let {
        (600_000L - (clock() - it.started)).coerceIn(0, 600_000)
    } ?: 0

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
}
