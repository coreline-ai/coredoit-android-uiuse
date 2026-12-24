package com.coredoit.coredoit_android_use.session

import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import java.io.File
import java.security.KeyStore
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The list alone, for computers that prove a key of their own. There is no secret to keep here. */
internal open class RecordStore(private val file: File) : TrustedClients.Store {
    override fun read(): String? = if (file.isFile) file.readText() else null

    override fun write(text: String) {
        val next = File(file.path + ".new")
        next.outputStream().use {
            it.write(text.toByteArray())
            it.fd.sync()
        }
        check(next.renameTo(file))
    }

    override fun put(id: String, key: ByteArray) = Unit
    override fun mac(id: String, message: ByteArray): ByteArray? = null
    override fun keep(ids: Set<String>) = Unit
    override val keyed get() = false
    override fun erase() = check(!file.exists() || file.delete())
}

/**
 * Registrations of this installation only. Put [file] under noBackupFilesDir, which backup and device
 * transfer skip. Keys live in Android Keystore: they cannot be read back or copied, and removing the
 * app or its data deletes them.
 */
internal class TrustedStore(file: File) : RecordStore(file) {
    private val keys by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    override val keyed get() = true

    override fun put(id: String, key: ByteArray) = keys.setEntry(PREFIX + id,
        KeyStore.SecretKeyEntry(SecretKeySpec(key, KeyProperties.KEY_ALGORITHM_HMAC_SHA256)),
        KeyProtection.Builder(KeyProperties.PURPOSE_SIGN).build())

    override fun mac(id: String, message: ByteArray): ByteArray? {
        val key = keys.getKey(PREFIX + id, null) ?: return null
        return Mac.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256).run {
            init(key)
            doFinal(message)
        }
    }

    override fun keep(ids: Set<String>) = keys.aliases().toList()
        .filter { it.startsWith(PREFIX) && it.removePrefix(PREFIX) !in ids }.forEach(keys::deleteEntry)

    private companion object { const val PREFIX = "coredoit-trusted-" }
}
