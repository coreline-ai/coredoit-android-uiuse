package com.coredoit.coredoit_android_use.session

import java.security.MessageDigest

/**
 * Whose the running session is: one private computer or, once published, one approved service.
 * Android-free so that each rule can be tested; the application supplies what is live right now.
 */
internal class SessionAccess(
    /** This registration is still on the owner's list. */
    private val listed: (String) -> Boolean = { true },
    /** The registration of this computer, if it has one. */
    private val idOf: (String) -> String? = { null },
) {
    /**
     * [client] is this computer's registration, however it connected, so removing it always ends the
     * connection. [silent] is its name when nobody compared a number. [link] says that [peer] is the public key
     * it proves in every connection: such a grant outlives any one of them, and [view] means nothing for it.
     */
    class Recipient(val view: Any?, val credential: String, val peer: String?,
                    @Volatile var client: String? = null, val silent: String? = null, val link: Boolean = false) {
        /** It asked for something. Until then it only said hello, and another computer of the owner may come instead. */
        @Volatile var used = false
    }

    @Volatile var wireless: Recipient? = null

    // Stays set until the session ends: once such a session was public, its control belongs to the
    // approved service alone. An unfinished request must not inherit local control when the address closes.
    @Volatile var published = false

    /** From now on the session is [recipient]'s. A listed computer that needed a number still counts as listed. */
    fun hold(recipient: Recipient) {
        if (recipient.client == null) recipient.client = recipient.peer?.let(idOf)
        wireless = recipient
    }

    /**
     * Whose an MCP session is, compared again before each call. Once published it ends with the token
     * that opened it: calls still queued in it never run on a service approved later.
     */
    fun owner(service: () -> Any?): Any? = if (published) service() else null

    /** [service]: the one live token holds control without prompts. */
    fun mayControl(session: Boolean, service: () -> Boolean): Boolean = session && (!published || service())

    /** A remembered computer never takes over another one's connection: that needs the owner and a number. */
    fun free(peer: String): Boolean = !published && wireless.let { it == null || it.peer == peer }

    fun accepts(header: String?, view: Any?, running: Boolean): Boolean {
        val recipient = wireless?.takeUnless { it.link } ?: return false
        return running && recipient.view === view && holds(recipient, header)
    }

    /** The same for a computer that proved [key] in the connection this request came in. */
    fun acceptsLink(key: String, header: String?): Boolean {
        val recipient = wireless?.takeIf { it.link && it.peer == key } ?: return false
        if (!holds(recipient, header)) return false
        // Under the lock of [join]: whoever is replaced there cannot begin here.
        return synchronized(this) { (wireless === recipient).also { if (it) recipient.used = true } }
    }

    private fun holds(recipient: Recipient, header: String?) = !published && header != null &&
        recipient.client?.let(listed) != false &&
        MessageDigest.isEqual(header.toByteArray(), "Bearer ${recipient.credential}".toByteArray())

    /** Nobody but the owner's own computers can be on the other end. */
    fun ownersAlone(view: Any?, running: Boolean): Boolean =
        wireless.let { it == null || it.link || it.view === view && running }

    /**
     * Lets in the computer that proved [key]. While the session lasts it always gets the same recipient, so coming
     * back by another way is not a new approval. Null while somebody else uses the session. [prepare] runs before a
     * new one begins.
     */
    @Synchronized fun join(key: String, client: String?, name: String, credential: () -> String, prepare: () -> Unit): Recipient? {
        if (published) return null
        wireless?.let { if (it.link && it.peer == key) return it else if (!it.link || it.used) return null }
        prepare()
        return Recipient(null, credential(), key, client, silent = name, link = true).also { wireless = it }
    }

    /** Removing [client] ends this connection. An unidentified computer may be that one, so it ends too. */
    fun heldBy(client: String): Boolean = wireless.let { it != null && (it.client == client || it.peer == null) }
}
