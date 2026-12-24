package com.coredoit.coredoit_android_use.session

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Computers the owner chose to remember in a numbered prompt. Being listed replaces that number only:
 * it never starts a session, widens one or survives removal. Supply the wall clock in milliseconds.
 */
internal class TrustedClients(private val store: Store, private val clock: () -> Long) {
    /** Keys go in and only answers come out. Nothing here may travel in a backup. */
    interface Store {
        fun read(): String?
        /** Replaces the whole text or throws. */
        fun write(text: String)
        fun put(id: String, key: ByteArray)
        /** HMAC-SHA256, or null without a key for this id. */
        fun mac(id: String, message: ByteArray): ByteArray?
        /** Deletes every key except these. */
        fun keep(ids: Set<String>)
        /** Whether a registration is worthless without its key here. */
        val keyed: Boolean get() = true
        /** Forgets the whole text. That needs no room on the disk. */
        fun erase()
    }

    data class Entry(val id: String, val name: String, val created: Long, val used: Long)

    /** For the owner's side only. A peer sees one refusal, whatever the reason. */
    enum class Result { TRUSTED, UNKNOWN, EXPIRED, REVOKED }

    // The peer is a digest of the tailnet node the prompt was approved for, never a name.
    private data class Client(val entry: Entry, val peer: String, val ended: Boolean)

    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val random = SecureRandom()
    private val removed = linkedSetOf<String>()
    private var seen = 0L
    private var saved = 0L
    private var behind = false // what is stored is older than this list
    @Volatile private var clients: List<Client> = emptyList()

    /** Told an id after the owner removed it, so its live connection can end. Called without the lock. */
    @Volatile var onRemoved: ((String) -> Unit)? = null

    init {
        // Unreadable records are no records: the owner approves a number again.
        runCatching { store.read()?.let(::parse) }.onFailure { clients = emptyList(); seen = 0 }
        runCatching { store.keep(ids()) }
    }

    @Synchronized fun list(): List<Entry> {
        refresh()
        return clients.map { it.entry }
    }

    @Synchronized fun expired(id: String): Boolean {
        refresh()
        return clients.any { it.entry.id == id && it.ended }
    }

    /** Checked on every request of a connection that a registration opened. */
    fun active(id: String) = clients.any { it.entry.id == id }

    /** This computer's entry, also when it connects with a number or its entry has expired. */
    @Synchronized fun idOf(peer: String): String? = clients.find { it.peer == peer }?.entry?.id

    /** Whether this computer can be added. A full list is never emptied to make room. */
    @Synchronized fun room(peer: String) = clients.count { it.peer != peer } < LIMIT

    /**
     * Call only after the owner approved a number and chose to remember. One computer has one entry, so
     * registering it again retires its old key. [bind] runs before [remove] can. Returns "id key" once.
     */
    @Synchronized fun register(name: String, peer: String, bind: (String) -> Unit = {}): String? {
        val now = refresh()
        if (!PEER.matches(peer) || !room(peer)) return null
        val id = encoder.encodeToString(ByteArray(16).also(random::nextBytes))
        val key = ByteArray(32).also(random::nextBytes)
        val before = clients
        return try {
            store.put(id, key)
            clients = before.filter { it.peer != peer } + Client(Entry(id, name, now, now), peer, false)
            save(now)
            runCatching { store.keep(ids()) }
            before.filter { it.peer == peer }.forEach { forget(it.entry.id) }
            bind(id)
            id + " " + encoder.encodeToString(key)
        } catch (_: Exception) {
            clients = before
            runCatching { store.keep(ids()) }
            null
        } finally {
            key.fill(0)
        }
    }

    /**
     * [open] runs only for TRUSTED, under the same lock as [remove], and says whether it connected.
     * Only a real connection counts as use.
     */
    @Synchronized fun check(id: String, peer: String, message: String, proof: String, open: (Entry) -> Boolean): Result {
        val now = refresh()
        val client = clients.find { it.entry.id == id } ?: return if (id in removed) Result.REVOKED else Result.UNKNOWN
        val expected = sign(id, message) ?: return Result.UNKNOWN
        if (!MessageDigest.isEqual(expected.toByteArray(), proof.toByteArray()) || client.peer != peer) return Result.UNKNOWN
        if (client.ended) return Result.EXPIRED
        if (open(client.entry)) {
            clients = clients.map { if (it === client) it.copy(entry = it.entry.copy(used = now)) else it }
            // Failing to record it only makes the registration end sooner.
            runCatching { save(now) }
        }
        return Result.TRUSTED
    }

    /** For a connection that proved [peer]'s own key. Null when that computer is not listed or has ended. */
    @Synchronized fun find(peer: String): Entry? {
        refresh()
        return clients.find { it.peer == peer && !it.ended }?.entry
    }

    /** That computer really connected. */
    @Synchronized fun use(id: String) {
        val now = refresh()
        clients = clients.map { if (it.entry.id == id && !it.ended) it.copy(entry = it.entry.copy(used = now)) else it }
        runCatching { save(now) }
    }

    /** Every computer that may still connect. */
    @Synchronized fun peers(): List<String> {
        refresh()
        return clients.filterNot { it.ended }.map { it.peer }
    }

    @Synchronized fun sign(id: String, message: String): String? =
        runCatching { store.mac(id, message.toByteArray(Charsets.UTF_8)) }.getOrNull()?.let(encoder::encodeToString)

    /** Throws when nothing could be stored; the entry stays unusable in this process either way. */
    fun remove(id: String) = discard { it.entry.id == id }

    fun clear() = discard { true }

    private fun discard(which: (Client) -> Boolean) {
        val gone = mutableListOf<String>()
        try {
            synchronized(this) {
                clients.filter(which).mapTo(gone) { it.entry.id }
                clients = clients.filterNot(which)
                gone.forEach(::forget)
                // Either step alone makes a keyed registration useless. Always try both.
                val key = runCatching { store.keep(ids()) }
                val record = runCatching { save(maxOf(seen, clock())) }
                if (record.isFailure && !(store.keyed && key.isSuccess)) {
                    if (store.keyed) throw checkNotNull(record.exceptionOrNull())
                    // A restart would bring the removed one back. Better to lose the others, until [refresh] can write them.
                    store.erase()
                }
            }
        } finally {
            gone.forEach { onRemoved?.invoke(it) }
        }
    }

    private fun forget(id: String) {
        if (removed.size >= 16) removed.remove(removed.first())
        removed.add(id)
    }

    private fun ids() = clients.mapTo(mutableSetOf()) { it.entry.id }

    /**
     * Ends registrations unused for 30 days, for good. A clock set back past the latest time seen here
     * could hide that, so it ends every existing registration. The owner can approve a number again.
     */
    private fun refresh(): Long {
        val now = clock()
        val back = now < seen - SLACK
        val next = clients.map { if (!it.ended && (back || now - it.entry.used >= LIFETIME)) it.copy(ended = true) else it }
        val changed = next != clients
        clients = next
        seen = if (back) now else maxOf(seen, now)
        if (behind || clients.isNotEmpty() && (changed || back || seen - saved >= 3_600_000L)) runCatching { save(seen) }
        return now
    }

    private fun save(now: Long) {
        seen = maxOf(seen, now)
        behind = true
        store.write((listOf("1 $seen") + clients.map {
            val name = encoder.encodeToString(it.entry.name.toByteArray())
            "${it.entry.id} ${it.peer} ${it.entry.created} ${it.entry.used} ${if (it.ended) 1 else 0} $name"
        }).joinToString("\n"))
        behind = false
        saved = seen
    }

    private fun parse(text: String) {
        val lines = text.lines()
        seen = checkNotNull(HEAD.matchEntire(lines.first())).groupValues[1].toLong()
        saved = seen
        clients = lines.drop(1).map { line ->
            val (id, peer, created, used, ended, name) = checkNotNull(LINE.matchEntire(line)).destructured
            Client(Entry(id, String(Base64.getUrlDecoder().decode(name)), created.toLong(), used.toLong()), peer, ended == "1")
        }
        check(clients.size <= LIMIT && ids().size == clients.size && clients.distinctBy { it.peer }.size == clients.size)
    }

    companion object {
        const val LIMIT = 3
        const val LIFETIME = 30 * 86_400_000L
        /** Ordinary time corrections. */
        private const val SLACK = 300_000L
        private val PEER = Regex("[A-Za-z0-9_-]{43}")
        private val HEAD = Regex("1 ([0-9]{1,15})")
        private val LINE = Regex("([A-Za-z0-9_-]{22}) ([A-Za-z0-9_-]{43}) ([0-9]{1,15}) ([0-9]{1,15}) ([01]) ([A-Za-z0-9_-]{1,640})")
    }
}
