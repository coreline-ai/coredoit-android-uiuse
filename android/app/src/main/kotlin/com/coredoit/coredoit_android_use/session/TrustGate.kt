package com.coredoit.coredoit_android_use.session

import java.security.SecureRandom
import java.util.Base64

/**
 * Lets a remembered computer skip the numbered prompt of one session the owner started. Every connection
 * answers a new question tied to this device, that computer and the current session. Both sides prove the
 * shared key, so a copied answer, another device or a reused name is refused.
 * Supply the elapsed clock in milliseconds.
 */
internal class TrustGate(
    private val clients: TrustedClients,
    /** This device's own private host name, not one the peer sent. */
    private val host: () -> String?,
    /** Changes with the session, app or permission; null while stopped, locked or not private. */
    private val generation: () -> Any?,
    private val clock: () -> Long,
    /** Opens a fresh connection exactly like an approved number and returns its new credential. */
    private val connect: (TrustedClients.Entry, String) -> String?,
) {
    private class Question(val text: String, val peer: String, val host: String, val generation: Any, val asked: Long)

    private val random = SecureRandom()
    private var question: Question? = null

    /** The same reply for every computer, remembered or not. A new question replaces the last one. */
    @Synchronized fun ask(peer: String): String? {
        question = null
        val current = generation() ?: return null
        val name = host() ?: return null
        val text = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        question = Question(text, peer, name, current, clock())
        return text
    }

    /** One attempt per question. Null for every refusal: the computer then asks for a number. */
    fun answer(reply: PairRequest.Answer): String? {
        val asked = synchronized(this) { question.also { question = null } } ?: return null
        fun current() = clock() - asked.asked in 0L until 30_000L && generation() == asked.generation && host() == asked.host
        if (asked.peer != reply.peer || !current()) return null
        fun text(role: String, vararg extra: String) =
            (listOf(VERSION, role, reply.id, asked.text, reply.nonce, asked.host) + extra).joinToString("\n")
        var result: String? = null
        clients.check(reply.id, reply.peer, text("client"), reply.proof) { entry ->
            if (current()) connect(entry, reply.peer)?.let { token ->
                // The device proves itself too, over the very credential it hands out.
                result = clients.sign(entry.id, text("device", token))?.let { "$token $it" }
            }
            result != null
        }
        return result
    }

    private companion object { const val VERSION = "coredoit-trust-v1" }
}
