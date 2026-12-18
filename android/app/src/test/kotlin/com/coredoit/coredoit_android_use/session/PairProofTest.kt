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
}
