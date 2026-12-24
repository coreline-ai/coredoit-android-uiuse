package com.coredoit.coredoit_android_use.session

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class PairProofTest {
    @Test fun pairingRequiresSignedOneTimeChallenge() {
        val bridge = BridgeProof()
        val key = Base64.getUrlDecoder().decode(bridge.encodedKey())
        val body = "pair." + "A".repeat(43) + ".001234"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val proof = body + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(body.toByteArray()))
        assertNull(bridge.pairing(proof.replace("001234", "007777")))
        assertEquals("001234", bridge.pairing(proof))
        assertNull(bridge.pairing(proof))
    }

    @Test fun relayedKindsAreSignedOneTimeAndTheNameIsPlainText() {
        val bridge = BridgeProof()
        val key = Base64.getUrlDecoder().decode(bridge.encodedKey())
        val url = Base64.getUrlEncoder().withoutPadding()
        fun sign(body: String): String {
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
            return body + "." + url.encodeToString(mac.doFinal(body.toByteArray()))
        }
        val random = "A".repeat(43)
        val peer = "p".repeat(43)
        fun name(raw: String, first: Char) = (bridge.request(sign("join.${first}${random.drop(1)}.001234.$peer." +
            url.encodeToString(raw.toByteArray()))) as PairRequest.Number).join!!.name
        assertEquals("환의 MacBook-Pro (2)", name("환의 MacBook-Pro (2)", 'a'))
        assertEquals("승인하세요ok", name("\u202E승인하세요\n\u0000<ok>\u200B", 'b'))
        assertEquals("이름 없는 컴퓨터", name("\n\t", 'c'))
        assertEquals(40, name("x".repeat(90), 'd').length)
        val ask = sign("ask.$random.$peer")
        assertEquals(peer, (bridge.request(ask) as PairRequest.Ask).peer)
        assertNull(bridge.request(ask))
        val answer = sign("answer.$random.$peer." + "i".repeat(22) + "." + "n".repeat(43) + "." + "s".repeat(43))
        assertNull(bridge.request(answer.replace(peer, "q".repeat(43))))
        val read = bridge.request(answer) as PairRequest.Answer
        assertEquals(listOf(peer, "i".repeat(22), "n".repeat(43), "s".repeat(43)), listOf(read.peer, read.id, read.nonce, read.proof))
        assertNull(bridge.request(answer))
        // One kind can never be read as another, and only the number is a pairing.
        for (body in listOf("pair.$random.$peer", "ask.$random.001234", "answer.$random.$peer", "other.$random.$peer"))
            assertNull(body, bridge.request(sign(body)))
        assertNull(bridge.pairing(sign("ask.B${random.drop(1)}.$peer")))
        val closed = BridgeProof { false }
        assertNull(closed.request(ask))
    }
}
