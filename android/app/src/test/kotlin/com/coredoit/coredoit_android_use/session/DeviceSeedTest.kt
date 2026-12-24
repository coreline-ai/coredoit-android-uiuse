package com.coredoit.coredoit_android_use.session

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeviceSeedTest {
    @get:Rule val folder = TemporaryFolder()

    private class Vault : DeviceSeed.Vault {
        var lost = false
        var busy = false
        override fun seal(plain: ByteArray) = plain.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
        override fun open(sealed: ByteArray): ByteArray? {
            if (busy) throw java.security.ProviderException("busy")
            return if (lost) null else seal(sealed)
        }
    }

    private val vault = Vault()
    private val file by lazy { File(folder.root, "seed") }
    private var replaced = 0
    private fun read() = DeviceSeed(file, vault).read { replaced++ }

    @Test fun oneSecretForThisDeviceAndNeverInTheOpen() {
        val seed = read()
        assertEquals(32, seed.size)
        assertArrayEquals(seed, read())
        assertFalse(file.readBytes().contentEquals(seed))
        assertEquals(0, replaced)
    }

    @Test fun aLostKeyMakesAnotherDeviceAndSaysSo() {
        val seed = read()
        vault.lost = true
        val other = read()
        assertEquals(1, replaced)
        assertFalse(seed.contentEquals(other))
        vault.lost = false
        assertArrayEquals(other, read())
    }

    @Test fun aBusyKeystoreDoesNotCostTheOwnerEveryComputer() {
        val seed = read()
        vault.busy = true
        assertThrows(java.security.ProviderException::class.java) { read() }
        vault.busy = false
        assertArrayEquals(seed, read())
        assertEquals(0, replaced)
    }

    @Test fun aFileThatIsNoSecretIsReplaced() {
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(32, read().size)
        assertEquals(1, replaced)
    }
}
