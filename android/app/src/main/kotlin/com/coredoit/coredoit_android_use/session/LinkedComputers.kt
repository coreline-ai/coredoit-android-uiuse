package com.coredoit.coredoit_android_use.session

/**
 * Computers whose owner typed the number of this screen, known by their public key. Being listed lets one connect to
 * a session the owner started, and nothing else. The older registrations are a list of their own.
 * Supply the wall clock for what is kept and the elapsed one for what is not.
 */
internal class LinkedComputers(store: TrustedClients.Store, wall: () -> Long, private val elapsed: () -> Long) {
    /** [id] is null for a computer that is let in once and never written down. */
    class Known(val id: String?, val name: String)

    private class Guest(val key: String, val name: String, val since: Long)

    private val saved = TrustedClients(store, wall)
    private var guest: Guest? = null
    // While a session runs its guest stays, however long ago the number was typed.
    private var used = false

    /** Told an id after the owner removed it. */
    var onRemoved: ((String) -> Unit)? by saved::onRemoved

    fun list(): List<TrustedClients.Entry> = saved.list()
    fun expired(id: String) = saved.expired(id)
    fun active(id: String) = saved.active(id)

    @Synchronized fun guest(): String? {
        if (!used && guest?.let { elapsed() - it.since !in 0 until PATIENCE } == true) guest = null
        return guest?.name
    }

    /** Everyone who may connect now. */
    @Synchronized fun keys(): List<String> {
        guest()
        return (saved.peers() + listOfNotNull(guest?.key)).distinct()
    }

    /** Those that may also come from another network: a guest is in the Wi-Fi of the owner or nowhere. */
    fun lasting(): List<String> = saved.peers()

    enum class Kept { SAVED, ONCE, FULL, FAILED }

    /** Call only after the numbers matched. [once] also ends what was saved of this computer before. */
    @Synchronized fun add(key: String, name: String, once: Boolean): Kept {
        if (once) {
            saved.idOf(key)?.let { if (runCatching { saved.remove(it) }.isFailure) return Kept.FAILED }
            guest = Guest(key, name, elapsed())
            used = false
            return Kept.ONCE
        }
        if (!saved.room(key)) return Kept.FULL
        if (saved.register(name, key) == null) return Kept.FAILED
        if (guest?.key == key) guest = null
        return Kept.SAVED
    }

    /** The computer that proved [key], if it may connect. */
    @Synchronized fun find(key: String): Known? {
        saved.find(key)?.let { return Known(it.id, it.name) }
        guest()
        return guest?.takeIf { it.key == key }?.let { Known(null, it.name) }
    }

    /** [computer] got the session. Only that keeps it on the list for another thirty days. */
    @Synchronized fun came(computer: Known) {
        if (computer.id != null) saved.use(computer.id) else used = true
    }

    fun remove(id: String) = saved.remove(id)

    /** The one session of a guest is over, whether it came or not. */
    @Synchronized fun sessionEnded() {
        guest = null
        used = false
    }

    @Synchronized fun sessionStarted() { if (guest() != null) used = true }

    /** This device is another one from now on, so nobody could connect with an old entry. */
    fun clear() {
        sessionEnded()
        saved.clear()
    }

    private companion object { const val PATIENCE = 3_600_000L }
}
