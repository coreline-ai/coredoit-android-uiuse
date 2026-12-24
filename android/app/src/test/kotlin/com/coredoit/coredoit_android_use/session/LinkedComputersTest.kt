package com.coredoit.coredoit_android_use.session

import com.coredoit.coredoit_android_use.session.LinkedComputers.Kept
import org.junit.Assert.*
import org.junit.Test

class LinkedComputersTest {
    private val day = 86_400_000L
    private var wall = 1_800_000_000_000L
    private var elapsed = 5_000L
    private val store = MemoryStore().apply { keyed = false }
    private fun open() = LinkedComputers(store, { wall }, { elapsed })
    private var linked = open()
    private fun enter(key: String) = linked.find(key)?.also(linked::came)

    @Test fun aSavedComputerIsKnownByItsKeyAfterARestart() {
        assertNull(enter(peer('a')))
        assertEquals(Kept.SAVED, linked.add(peer('a'), "서재 Mac", once = false))
        linked = open()
        assertEquals(listOf(peer('a')), linked.keys())
        assertEquals("서재 Mac", enter(peer('a'))!!.name)
        assertNull(enter(peer('b')))
        assertNull(linked.guest())
        // The list is not a secret, and nothing that opens a connection is in it.
        assertEquals(emptyMap<String, ByteArray>(), store.keys.filterValues { it.isEmpty() })
    }

    @Test fun pairingAgainReplacesTheEntryAndAFullListTakesNobody() {
        for (name in "abc") assertEquals(Kept.SAVED, linked.add(peer(name), "Mac $name", once = false))
        val first = enter(peer('a'))!!.id
        assertEquals(Kept.SAVED, linked.add(peer('a'), "새 이름", once = false))
        assertNotEquals(first, enter(peer('a'))!!.id)
        assertEquals(3, linked.list().size)
        assertEquals(Kept.FULL, linked.add(peer('d'), "네 번째", once = false))
        // Once needs no room.
        assertEquals(Kept.ONCE, linked.add(peer('d'), "네 번째", once = true))
        assertEquals("네 번째", enter(peer('d'))!!.name)
    }

    @Test fun aFailingDiskIsNotASavedComputer() {
        store.full = true
        assertEquals(Kept.FAILED, linked.add(peer('a'), "Mac", once = false))
        assertNull(enter(peer('a')))
        assertEquals(emptyList<String>(), linked.keys())
    }

    @Test fun aGuestStaysForOneSessionAndIsNeverWrittenDown() {
        assertEquals(Kept.ONCE, linked.add(peer('g'), "회의실 PC", once = true))
        assertNull(store.text)
        assertEquals(listOf(peer('g')), linked.keys())
        assertEquals("never from another network", emptyList<String>(), linked.lasting())
        assertEquals("회의실 PC", linked.guest())
        linked.sessionStarted()
        elapsed += 10 * 3_600_000L // however long it lasts
        assertNull(enter(peer('g'))!!.id)
        linked.sessionEnded()
        assertNull(enter(peer('g')))
        assertNull(linked.guest())
        assertEquals(emptyList<String>(), linked.keys())
    }

    @Test fun aGuestDoesNotWaitForeverForASession() {
        linked.add(peer('g'), "회의실 PC", once = true)
        elapsed += 3_600_000L
        assertNull(enter(peer('g')))
        linked.add(peer('g'), "회의실 PC", once = true)
        elapsed += 3_599_000L
        assertEquals(listOf(peer('g')), linked.keys())
        // A guest that is saved afterwards is one computer.
        assertEquals(Kept.SAVED, linked.add(peer('g'), "회의실 PC", once = false))
        assertNull(linked.guest())
        assertEquals(1, linked.keys().size)
    }

    @Test fun thirtyDaysWithoutUseEndItAndUseKeepsIt() {
        linked.add(peer('a'), "Mac", once = false)
        repeat(3) {
            wall += 29 * day
            assertNotNull(enter(peer('a')))
        }
        wall += 30 * day
        assertNull(enter(peer('a')))
        assertEquals(emptyList<String>(), linked.keys())
        assertTrue(linked.expired(linked.list().single().id))
        // The owner types a number again.
        assertEquals(Kept.SAVED, linked.add(peer('a'), "Mac", once = false))
        assertNotNull(enter(peer('a')))
    }

    @Test fun removingOneSaysSoAndEndsIt() {
        val gone = mutableListOf<String>()
        linked.onRemoved = { gone += it }
        linked.add(peer('a'), "Mac", once = false)
        linked.add(peer('b'), "PC", once = false)
        val id = enter(peer('a'))!!.id!!
        assertTrue(linked.active(id))
        linked.remove(id)
        assertEquals(listOf(id), gone)
        assertFalse(linked.active(id))
        assertNull(enter(peer('a')))
        assertEquals(listOf(peer('b')), linked.keys())
        linked.clear()
        assertEquals(2, gone.size)
        assertEquals(emptyList<String>(), open().keys())
    }

    @Test fun aFullDiskDoesNotBringARemovedComputerBack() {
        linked.add(peer('a'), "Mac", once = false)
        linked.add(peer('b'), "PC", once = false)
        store.full = true
        linked.remove(linked.find(peer('a'))!!.id!!)
        assertEquals(listOf(peer('b')), linked.keys())
        // Killed now, the device knows nobody. That is safe: the owner types a number again.
        assertEquals(emptyList<String>(), open().keys())
        store.full = false
        // It goes on, so the one that stays is written down as soon as there is room.
        assertEquals(1, linked.list().size)
        assertEquals(listOf(peer('b')), open().keys())
        // Nothing worked at all: the owner hears of it, and the computer is out for now.
        store.full = true
        store.stuck = true
        assertThrows(Exception::class.java) { linked.remove(linked.find(peer('b'))!!.id!!) }
        assertNull(linked.find(peer('b')))
        store.full = false
        linked.list()
        assertEquals("the last one too", emptyList<String>(), open().keys())
    }

    @Test fun onceEndsWhatWasSavedAndRemovingEndsBoth() {
        linked.add(peer('a'), "Mac", once = false)
        assertEquals(Kept.ONCE, linked.add(peer('a'), "Mac", once = true))
        assertEquals(0, linked.list().size)
        assertNull(enter(peer('a'))!!.id)
        linked.sessionEnded()
        assertNull(enter(peer('a')))
        assertEquals(emptyList<String>(), open().keys())
    }

    @Test fun askingAloneIsNoUse() {
        linked.add(peer('a'), "Mac", once = false)
        repeat(30) { wall += day; if (it < 29) assertNotNull(linked.find(peer('a'))) }
        assertNull(linked.find(peer('a')))
    }
}
