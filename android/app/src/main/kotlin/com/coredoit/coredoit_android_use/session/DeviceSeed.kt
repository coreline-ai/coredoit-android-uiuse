package com.coredoit.coredoit_android_use.session

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The secret that makes this device the one a computer saved. Put [file] under noBackupFilesDir: a copy on another
 * device would be the same device to every computer.
 */
internal class DeviceSeed(private val file: File, private val vault: Vault = KeystoreVault()) {
    interface Vault {
        fun seal(plain: ByteArray): ByteArray
        /** Null when it can never be read again. Throws when it might be next time. */
        fun open(sealed: ByteArray): ByteArray?
    }

    /** [replaced] runs when the old secret is gone for good: every computer has to pair again. */
    @Synchronized fun read(replaced: () -> Unit): ByteArray {
        if (file.isFile) {
            vault.open(file.readBytes())?.takeIf { it.size == SIZE }?.let { return it }
            replaced()
        }
        val seed = ByteArray(SIZE).also(SecureRandom()::nextBytes)
        val next = File(file.path + ".new")
        next.outputStream().use {
            it.write(vault.seal(seed))
            it.fd.sync()
        }
        check(next.renameTo(file))
        return seed
    }

    private companion object { const val SIZE = 32 }
}

/** The key never leaves Android Keystore, and goes with the app or its data. */
internal class KeystoreVault : DeviceSeed.Vault {
    private val keys by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    override fun seal(plain: ByteArray): ByteArray {
        val key = keys.getKey(NAME, null) as SecretKey? ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(NAME, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
        return Cipher.getInstance(CIPHER).run {
            init(Cipher.ENCRYPT_MODE, key)
            iv + doFinal(plain)
        }
    }

    override fun open(sealed: ByteArray): ByteArray? {
        val key = keys.getKey(NAME, null) as SecretKey? ?: return null
        if (sealed.size <= IV) return null
        return try {
            Cipher.getInstance(CIPHER).run {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, IV))
                doFinal(sealed, IV, sealed.size - IV)
            }
        } catch (_: AEADBadTagException) {
            null
        } catch (_: KeyPermanentlyInvalidatedException) {
            null
        }
    }

    private companion object {
        const val NAME = "coredoit-device"
        const val CIPHER = "AES/GCM/NoPadding"
        const val IV = 12
    }
}
