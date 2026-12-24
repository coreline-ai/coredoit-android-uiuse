package com.coredoit.coredoit_android_use.session

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.Assert.*
import org.junit.Test

class TrustGateTest {
    private var wall = 1_800_000_000_000L
    private var now = 0L
    private var host: String? = "coredoit-use.example.ts.net"
    private var session: Any? = "clock:control:1"
    private val clients = TrustedClients(MemoryStore()) { wall }
    private val opened = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val gate = gate(clients)
    private val registration = checkNotNull(clients.register("Mac", peer('a'))).split(' ')
    private val nonce = "n".repeat(43)

    private fun gate(list: TrustedClients) = TrustGate(list, { host }, { session }, { now }) { entry, peer ->
        opened += "${entry.name}:$peer"
        "%022d".format(opened.size)
    }

    private fun said(role: String, question: String, vararg more: String) =
        (listOf("coredoit-trust-v1", role, registration[0], question, nonce, "coredoit-use.example.ts.net") + more).joinToString("\n")

    private fun reply(question: String, peer: String = peer('a'), key: String = registration[1], role: String = "client") =
        PairRequest.Answer(peer, registration[0], nonce, signed(key, said(role, question)))

    @Test fun bothSidesProveTheKeyAndEveryConnectionGetsANewCredential() {
        val first = checkNotNull(gate.ask(peer('a')))
        val (token, proof) = checkNotNull(gate.answer(reply(first))).split(' ')
        assertEquals(22, token.length)
        assertEquals(signed(registration[1], said("device", first, token)), proof)
        val second = checkNotNull(gate.ask(peer('a')))
        assertNotEquals(first, second)
        assertNotEquals(token, checkNotNull(gate.answer(reply(second))).substringBefore(' '))
        assertEquals(listOf("Mac:" + peer('a'), "Mac:" + peer('a')), opened)
    }

    @Test fun questionIsForOneComputerOneTimeAndHalfAMinute() {
        val used = checkNotNull(gate.ask(peer('a')))
        assertNotNull(gate.answer(reply(used)))
        assertNull(gate.answer(reply(used)))
        gate.ask(peer('a'))
        assertNull(gate.answer(reply(used)))
        val copied = checkNotNull(gate.ask(peer('b')))
        assertNull(gate.answer(reply(copied, peer('b'))))
        assertNull(gate.answer(reply(checkNotNull(gate.ask(peer('b'))))))
        assertNull(gate.answer(reply(checkNotNull(gate.ask(peer('a'))), key = "k".repeat(43))))
        // The device's own proof cannot be sent back as the computer's.
        assertNull(gate.answer(reply(checkNotNull(gate.ask(peer('a'))), role = "device")))
        val late = checkNotNull(gate.ask(peer('a')))
        now += 30_000
        assertNull(gate.answer(reply(late)))
        val before = checkNotNull(gate.ask(peer('a')))
        now -= 1
        assertNull(gate.answer(reply(before)))
        assertEquals(1, opened.size)
    }

    @Test fun noSessionLockOrChangeMeansNoAccess() {
        for (closed in listOf<() -> Unit>({ session = null }, { host = null })) {
            closed()
            assertNull(gate.ask(peer('a')))
            session = "clock:control:1"
            host = "coredoit-use.example.ts.net"
        }
        val changes = listOf<() -> Unit>({ session = null }, { session = "clock:control:2" },
            { session = "notes:control:1" }, { session = "clock:read:1" }, { host = "coredoit-use-1.example.ts.net" })
        for (change in changes) {
            val question = checkNotNull(gate.ask(peer('a')))
            change()
            assertNull(gate.answer(reply(question)))
            session = "clock:control:1"
            host = "coredoit-use.example.ts.net"
        }
        assertTrue(opened.isEmpty())
        assertNotNull(gate.answer(reply(checkNotNull(gate.ask(peer('a'))))))
    }

    @Test fun answerForAnotherDeviceIsRefusedEvenWithTheSameKey() {
        val question = checkNotNull(gate.ask(peer('a')))
        val elsewhere = said("client", question).replace("coredoit-use.", "coredoit-use-1.")
        assertNull(gate.answer(PairRequest.Answer(peer('a'), registration[0], nonce, signed(registration[1], elsewhere))))
        // Another installation has another key store.
        val other = gate(TrustedClients(MemoryStore()) { wall })
        assertNull(other.answer(reply(checkNotNull(other.ask(peer('a'))))))
        assertTrue(opened.isEmpty())
    }

    @Test fun expiredRemovedAndRefusedConnectionsGiveNothing() {
        wall += 31 * 86_400_000L
        assertNull(gate.answer(reply(checkNotNull(gate.ask(peer('a'))))))
        val (id, key) = checkNotNull(clients.register("Mac", peer('a'))).split(' ')
        fun fresh(list: TrustGate): String? {
            val question = checkNotNull(list.ask(peer('a')))
            val text = said("client", question).replace(registration[0], id)
            return list.answer(PairRequest.Answer(peer('a'), id, nonce, signed(key, text)))
        }
        assertNull(fresh(TrustGate(clients, { host }, { session }, { now }) { _, _ -> null }))
        assertNotNull(fresh(gate))
        clients.remove(id)
        assertNull(fresh(gate))
        assertEquals(1, opened.size)
    }

    @Test(timeout = 10000) fun simultaneousAnswersOpenOneConnection() {
        val pool = Executors.newFixedThreadPool(8)
        try {
            repeat(20) { round ->
                val answer = reply(checkNotNull(gate.ask(peer('a'))))
                val results = pool.invokeAll(List(8) { Callable { gate.answer(answer) } }).map { it.get() }
                assertEquals(1, results.count { it != null })
                assertEquals(round + 1, opened.size)
            }
        } finally { pool.shutdownNow() }
    }
}
