package com.coredoit.coredoit_android_use.session

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** What the private child relayed for one tailnet peer. The kind is part of the signed text. */
internal sealed interface PairRequest {
    /** A number to approve. [join] is set when that computer could also be remembered. */
    class Number(val number: String, val join: Join?) : PairRequest
    class Join(val peer: String, val name: String)
    class Ask(val peer: String) : PairRequest
    class Answer(val peer: String, val id: String, val nonce: String, val proof: String) : PairRequest
}

/** Ephemeral challenge key shared with the child process over its private stdin. */
class BridgeProof(private val enabled: () -> Boolean = { true }) {
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val key = SecretKeySpec(ByteArray(32).also(SecureRandom()::nextBytes), "HmacSHA256")
    private val recent = linkedSetOf<String>()

    internal fun pairing(value: String): String? = (request(value) as? PairRequest.Number)?.number

    @Synchronized
    internal fun request(value: String): PairRequest? {
        if (!enabled() || value.length > 512 || !value.matches(SIGNED)) return null
        val message = value.substringBeforeLast('.')
        val mac = Mac.getInstance("HmacSHA256").apply { init(key) }
        val expected = encoder.encodeToString(mac.doFinal(message.toByteArray(Charsets.US_ASCII)))
        if (!java.security.MessageDigest.isEqual(expected.toByteArray(), value.substringAfterLast('.').toByteArray())) return null
        if (!pairings.add(message)) return null
        val part = message.split('.')
        return when (part[0]) {
            "pair" -> PairRequest.Number(part[2], null)
            "join" -> PairRequest.Number(part[2], PairRequest.Join(part[3], displayName(part[4])))
            "ask" -> PairRequest.Ask(part[2])
            else -> PairRequest.Answer(part[2], part[3], part[4], part[5])
        }
    }

    /**
     * The key of the computer behind a request. The link process saw it proved in that very connection and says so here.
     * No other text that this key signs starts the same way.
     */
    internal fun linked(value: String): String? {
        if (!enabled() || !LINKED.matches(value)) return null
        val (peer, signature) = value.split('.')
        val mac = Mac.getInstance("HmacSHA256").apply { init(key) }
        val expected = encoder.encodeToString(mac.doFinal("link.$peer".toByteArray(Charsets.US_ASCII)))
        return peer.takeIf { java.security.MessageDigest.isEqual(expected.toByteArray(), signature.toByteArray()) }
    }

    /** The peer chose this text and the owner reads it: letters, digits and plain marks on one line only. */
    private fun displayName(encoded: String): String {
        val raw = runCatching { String(Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8) }.getOrDefault("")
        val plain = raw.codePoints().filter { Character.isLetterOrDigit(it) || it in PLAIN }.limit(40).toArray()
        return String(plain, 0, plain.size).trim().ifEmpty { "이름 없는 컴퓨터" }
    }

    private val pairings = mutableSetOf<String>()

    fun encodedKey(): String = encoder.encodeToString(key.encoded)

    @Synchronized
    internal fun answer(nonce: String): String? {
        if (nonce.length != 43 || !enabled() || nonce in recent) return null
        val decoded = try {
            Base64.getUrlDecoder().decode(nonce)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (decoded.size != 32 || encoder.encodeToString(decoded) != nonce) return null
        // The client generates a new random challenge for each connection.
        if (recent.size >= 256) recent.remove(recent.first())
        recent.add(nonce)
        val mac = Mac.getInstance("HmacSHA256").apply { init(key) }
        return encoder.encodeToString(mac.doFinal(nonce.toByteArray(Charsets.US_ASCII)))
    }

    private companion object {
        const val B64 = "[A-Za-z0-9_-]{43}"
        // Every kind starts with the child's own one-use random value, so no text can repeat.
        val SIGNED = Regex("(pair[.]$B64[.][0-9]{6}|join[.]$B64[.][0-9]{6}[.]$B64[.][A-Za-z0-9_-]{1,128}" +
            "|ask[.]$B64[.]$B64|answer[.]$B64[.]$B64[.][A-Za-z0-9_-]{22}[.]$B64[.]$B64)[.]$B64")
        val LINKED = Regex("$B64[.]$B64")
        val PLAIN = " -_.'’()".map { it.code }.toSet()
    }
}
