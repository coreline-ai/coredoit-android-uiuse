package com.coredoit.coredoit_android_use.session

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Ephemeral challenge key shared with the child process over its private stdin. */
class BridgeProof(private val enabled: () -> Boolean = { true }) {
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val key = SecretKeySpec(ByteArray(32).also(SecureRandom()::nextBytes), "HmacSHA256")
    private val recent = linkedSetOf<String>()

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
}
