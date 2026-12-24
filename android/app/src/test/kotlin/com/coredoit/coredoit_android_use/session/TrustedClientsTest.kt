package com.coredoit.coredoit_android_use.session

import com.coredoit.coredoit_android_use.session.TrustedClients.Result
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test

/** Fails the way the device does: a missing key is null, a storage fault throws. */
internal class MemoryStore : TrustedClients.Store {
    var text: String? = null
    val keys = mutableMapOf<String, ByteArray>()
    var full = false
    var keystoreDown = false
    override var keyed = true
    var stuck = false
    override fun read() = text
    override fun erase() { if (stuck) throw java.io.IOException("stuck"); text = null }
    override fun write(text: String) { if (full) throw java.io.IOException("full"); this.text = text }
    override fun put(id: String, key: ByteArray) { if (keystoreDown) throw java.security.KeyStoreException(); keys[id] = key.copyOf() }
    override fun mac(id: String, message: ByteArray) = keys[id]?.let { hmac(it, message) }
    override fun keep(ids: Set<String>) { if (keystoreDown) throw java.security.KeyStoreException(); keys.keys.retainAll(ids) }
}

internal fun hmac(key: ByteArray, message: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(message) }

internal fun signed(key: String, message: String): String = Base64.getUrlEncoder().withoutPadding()
    .encodeToString(hmac(Base64.getUrlDecoder().decode(key), message.toByteArray()))

internal fun peer(name: Char) = name.toString().repeat(43)

class TrustedClientsTest {
    private val day = 86_400_000L
    private var now = 1_800_000_000_000L
    private val store = MemoryStore()
    private var clients = TrustedClients(store) { now }
    private val keys = mutableMapOf<String, String>()

    private fun add(name: String, peer: String): String {
        val (id, key) = checkNotNull(clients.register(name, peer)).split(' ')
        keys[id] = key
        return id
    }

    private fun restart() { clients = TrustedClients(store) { now } }

    private fun check(id: String, peer: String, key: String = keys.getValue(id), open: Boolean = true): Result {
        var opened = 0
        val result = clients.check(id, peer, "question", signed(key, "question")) { opened++; open }
        assertEquals(if (result == Result.TRUSTED) 1 else 0, opened)
        return result
    }

    @Test fun nothingIsRememberedByDefaultAndRegistrationsSurviveARestart() {
        assertEquals(emptyList<TrustedClients.Entry>(), clients.list())
        assertNull(store.text)
        assertEquals(Result.UNKNOWN, clients.check("i".repeat(22), peer('a'), "m", "p") { error("opened") })
        val id = add("사무실 Mac", peer('a'))
        restart()
        assertEquals(listOf(TrustedClients.Entry(id, "사무실 Mac", now, now)), clients.list())
        assertEquals(Result.TRUSTED, check(id, peer('a')))
        assertFalse(checkNotNull(store.text).contains(keys.getValue(id)))
        // Reinstalling or clearing data loses both parts; metadata alone is worthless.
        store.keys.clear()
        restart()
        assertEquals(Result.UNKNOWN, check(id, peer('a')))
    }

    @Test fun wrongKeyOtherComputerAndSameNameAreUnknown() {
        val first = add("Mac", peer('a'))
        val second = add("Mac", peer('b'))
        assertNotEquals(first, second)
        assertEquals(Result.UNKNOWN, check(first, peer('a'), keys.getValue(second)))
        assertEquals(Result.UNKNOWN, check(first, peer('b')))
        assertEquals(Result.UNKNOWN, clients.check(first, peer('a'), "another question",
            signed(keys.getValue(first), "question")) { error("opened") })
        assertEquals(Result.TRUSTED, check(first, peer('a')))
        assertEquals(Result.TRUSTED, check(second, peer('b')))
    }

    @Test fun thirtyDaysAfterTheLastConnectionItEndsForGood() {
        val id = add("Mac", peer('a'))
        now += 30 * day - 1
        // A refused connection is not a use.
        assertEquals(Result.TRUSTED, check(id, peer('a'), open = false))
        assertEquals(now - 30 * day + 1, clients.list().single().used)
        assertEquals(Result.TRUSTED, check(id, peer('a')))
        now += 30 * day
        assertEquals(Result.EXPIRED, check(id, peer('a')))
        assertTrue(clients.expired(id))
        now -= 60_000
        restart()
        assertEquals(Result.EXPIRED, check(id, peer('a')))
        assertEquals(1, clients.list().size)
    }

    @Test fun clockSetBackEndsEveryEarlierRegistration() {
        val id = add("Mac", peer('a'))
        now -= 200_000 // an ordinary correction
        assertEquals(Result.TRUSTED, check(id, peer('a')))
        now += 29 * day
        assertEquals(Result.TRUSTED, check(id, peer('a')))
        restart()
        now -= 2 * day
        assertEquals(Result.EXPIRED, check(id, peer('a')))
        now += 2 * day
        restart()
        assertEquals(Result.EXPIRED, check(id, peer('a')))
        // The owner can approve again, and only that new registration counts.
        val fresh = add("Mac", peer('b'))
        assertEquals(Result.TRUSTED, check(fresh, peer('b')))
        assertEquals(Result.EXPIRED, check(id, peer('a')))
    }

    @Test fun clockMovedFarAheadAndBackCannotKeepARegistration() {
        val id = add("Mac", peer('a'))
        now += 365 * day
        clients.list()
        restart()
        now -= 365 * day
        assertEquals(Result.EXPIRED, check(id, peer('a')))
        val fresh = add("Mac", peer('a'))
        restart()
        assertEquals(Result.TRUSTED, check(fresh, peer('a')))
        assertEquals(1, clients.list().size)
    }

    @Test fun fourthComputerIsRefusedAndNothingIsRemoved() {
        val ids = listOf('a', 'b', 'c').map { add("Mac $it", peer(it)) }
        assertFalse(clients.room(peer('d')))
        assertNull(clients.register("Mac d", peer('d')))
        assertEquals(ids, clients.list().map { it.id })
        assertEquals(3, store.keys.size)
        // The same computer keeps one entry, and its old key stops working.
        assertTrue(clients.room(peer('b')))
        val again = add("Mac b", peer('b'))
        assertEquals(3, clients.list().size)
        assertEquals(Result.REVOKED, check(ids[1], peer('b')))
        assertEquals(Result.TRUSTED, check(again, peer('b')))
        clients.remove(ids[0])
        assertTrue(clients.room(peer('d')))
    }

    @Test fun removalIsImmediateReportedAndPermanent() {
        val id = add("Mac", peer('a'))
        val other = add("Mini", peer('b'))
        val gone = mutableListOf<String>()
        clients.onRemoved = { gone += it; assertFalse(clients.active(it)) }
        assertTrue(clients.active(id))
        clients.remove(id)
        clients.remove(id)
        assertEquals(listOf(id), gone)
        assertEquals(Result.REVOKED, check(id, peer('a')))
        assertEquals(setOf(other), store.keys.keys)
        restart()
        assertEquals(Result.UNKNOWN, check(id, peer('a')))
        assertEquals(Result.TRUSTED, check(other, peer('b')))
        clients.clear()
        assertEquals(emptyList<TrustedClients.Entry>(), clients.list())
        assertTrue(store.keys.isEmpty())
    }

    @Test fun storageFaultsNeverLeaveAUsableRegistration() {
        store.full = true
        assertNull(clients.register("Mac", peer('a')))
        assertTrue(store.keys.isEmpty() && clients.list().isEmpty())
        store.full = false
        store.keystoreDown = true
        assertNull(clients.register("Mac", peer('a')))
        store.keystoreDown = false
        val id = add("Mac", peer('a'))
        // One failing half is enough to end it; both failing is reported to the owner.
        store.full = true
        clients.remove(id)
        store.full = false
        restart()
        assertEquals(Result.UNKNOWN, check(id, peer('a')))
        val next = add("Mac", peer('a'))
        store.full = true
        store.keystoreDown = true
        assertThrows(Exception::class.java) { clients.remove(next) }
        assertEquals(Result.REVOKED, check(next, peer('a')))
    }

    @Test fun damagedRecordsAreForgottenWithTheirKeys() {
        val good = add("Mac", peer('a')).let { checkNotNull(store.text) }
        val entry = good.lines()[1]
        for (bad in listOf("", "2 1", good + "\n", good + "\n" + entry, good.replace(" 0 ", " 7 "),
            (listOf(good) + listOf('b', 'c', 'd').map { entry.replace(peer('a'), peer(it)).replaceRange(0, 22, "$it".repeat(22)) }).joinToString("\n"))) {
            store.text = bad
            store.keys["i".repeat(22)] = ByteArray(32)
            restart()
            assertTrue(bad, clients.list().isEmpty() && store.keys.isEmpty())
        }
    }

    @Test(timeout = 10000) fun removalWaitsForAConnectionBeingOpenedAndThenEndsIt() {
        val id = add("Mac", peer('a'))
        val connected = java.util.concurrent.atomic.AtomicReference<String?>()
        val ended = CountDownLatch(1)
        clients.onRemoved = { if (connected.get() == it) ended.countDown() }
        val opening = CountDownLatch(1)
        val removing = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            pool.execute {
                clients.check(id, peer('a'), "q", signed(keys.getValue(id), "q")) {
                    opening.countDown()
                    removing.await()
                    Thread.sleep(100)
                    connected.set(it.id)
                    true
                }
            }
            opening.await()
            pool.execute { removing.countDown(); clients.remove(id) }
            assertTrue(ended.await(5, TimeUnit.SECONDS))
            assertFalse(clients.active(id))
        } finally { pool.shutdownNow() }
    }
}
