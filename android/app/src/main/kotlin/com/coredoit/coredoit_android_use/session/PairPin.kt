package com.coredoit.coredoit_android_use.session

import java.security.SecureRandom

/**
 * The numbers of one pairing screen. The link process counts the attempts, right before it answers one; this decides
 * what that means for the number shown. Supply the elapsed clock in milliseconds.
 */
internal class PairPin(private val clock: () -> Long, private val random: SecureRandom = SecureRandom()) {
    private val opened = clock()
    private var began = opened

    /** Null once this screen takes no more attempts. The owner has to open it again. */
    var number: String? = draw()
        private set
    /** Attempts left with this number. */
    var left = TRIES
        private set

    private fun draw() = "%06d".format(java.util.Locale.ROOT, random.nextInt(1_000_000))

    fun remainingMs(): Long = if (number == null) 0 else (began + LIFETIME - clock()).coerceIn(0, LIFETIME)

    /** Call about once a second. True when the number changed or ended. */
    fun tick(): Boolean {
        val now = clock()
        if (number == null || now - began in 0 until LIFETIME && now - opened in 0 until SCREEN) return false
        if (now - opened !in 0 until SCREEN) number = null else renew()
        return true
    }

    /** An attempt failed: [left] of this number and [all] of the screen remain. True when the number changed or ended. */
    fun tried(left: Int, all: Int): Boolean {
        if (number == null) return false
        this.left = left
        if (all > 0 && left > 0) return false
        if (all <= 0) number = null else renew()
        return true
    }

    /** It worked. A number is good for one computer. */
    fun close() { number = null }

    private fun renew() {
        number = draw()
        began = clock()
        left = TRIES
    }

    companion object {
        const val TRIES = 3
        const val LIFETIME = 120_000L
        /** Nobody needs longer, and nobody should find it open an hour later. */
        const val SCREEN = 600_000L
        fun shown(number: String) = number.take(3) + " " + number.drop(3)
    }
}
