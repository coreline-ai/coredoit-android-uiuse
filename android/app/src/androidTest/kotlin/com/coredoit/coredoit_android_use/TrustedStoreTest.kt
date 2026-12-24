package com.coredoit.coredoit_android_use

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.coredoit.coredoit_android_use.session.TrustedClients
import com.coredoit.coredoit_android_use.session.TrustedClients.Result
import com.coredoit.coredoit_android_use.session.TrustedStore
import java.io.File
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android Keystore. Skipped when this installation already remembers a computer. */
@RunWith(AndroidJUnit4::class)
class TrustedStoreTest {
    private val folder = InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir
    private val file = File(folder, "trusted-computers-test")
    private fun aliases() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.run {
        aliases().toList().filter { it.startsWith("coredoit-trusted-") }.associateWith { getKey(it, null) }
    }

    @Test fun keyStaysInsideKeystoreAndLeavesWithItsEntry() {
        assumeFalse(File(folder, "trusted-computers").exists() || aliases().isNotEmpty())
        try {
            val peer = "a".repeat(43)
            val (id, key) = checkNotNull(TrustedClients(TrustedStore(file), System::currentTimeMillis).register("Mac", peer)).split(' ')
            val stored = aliases()
            assertEquals(setOf("coredoit-trusted-$id"), stored.keys)
            assertNull(stored.values.single().encoded)
            assertFalse(file.readText().contains(key))
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(Base64.getUrlDecoder().decode(key), "HmacSHA256")) }
            val proof = Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal("question".toByteArray()))
            val restarted = TrustedClients(TrustedStore(file), System::currentTimeMillis)
            assertEquals(Result.TRUSTED, restarted.check(id, peer, "question", proof) { true })
            assertEquals(Result.UNKNOWN, restarted.check(id, peer, "another", proof) { error("opened") })
            restarted.remove(id)
            assertTrue(aliases().isEmpty())
            assertEquals(Result.UNKNOWN, TrustedClients(TrustedStore(file), System::currentTimeMillis)
                .check(id, peer, "question", proof) { error("opened") })
        } finally {
            TrustedStore(file).keep(emptySet())
            file.delete()
        }
    }
}
