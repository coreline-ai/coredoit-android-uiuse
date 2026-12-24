package com.coredoit.coredoit_android_use.session

import org.junit.Assert.*
import org.junit.Test

class PairPinTest {
    private var now = 1_000L
    private val pin = PairPin({ now })

    @Test fun sixDigitsThatMayBeginWithZero() {
        val all = List(3000) { PairPin({ now }).number!! }
        assertTrue(all.all { it.matches(Regex("[0-9]{6}")) })
        assertTrue(all.any { it.startsWith("0") })
        assertTrue(all.toSet().size > 2900)
        assertEquals("012 345", PairPin.shown("012345"))
    }

    @Test fun aNumberLastsTwoMinutesAndTheScreenTen() {
        val first = pin.number
        now += 119_999
        assertFalse(pin.tick())
        assertEquals(1L, pin.remainingMs())
        now += 1
        assertTrue(pin.tick())
        assertNotEquals(first, pin.number)
        assertEquals(120_000L, pin.remainingMs())
        repeat(3) { now += 120_000; assertTrue(pin.tick()); assertNotNull(pin.number) }
        now += 120_000
        assertTrue(pin.tick())
        assertNull(pin.number)
        assertEquals(0L, pin.remainingMs())
        assertFalse(pin.tick())
    }

    @Test fun threeAttemptsForANumberAndNineForTheScreen() {
        var before = pin.number
        for (all in 8 downTo 0) {
            now += 1_000
            val changed = pin.tried(all % 3, all)
            assertEquals(all % 3 == 0, changed)
            if (all == 0) assertNull(pin.number)
            else if (changed) {
                assertNotEquals(before, pin.number)
                assertEquals(PairPin.TRIES, pin.left)
                assertEquals(120_000L, pin.remainingMs())
            } else {
                assertEquals(before, pin.number)
                assertEquals(all % 3, pin.left)
            }
            before = pin.number
        }
        assertFalse(pin.tried(0, 0))
        now += 120_000
        assertFalse(pin.tick())
        assertNull(pin.number)
    }

    @Test fun aUsedNumberDoesNotComeBack() {
        pin.close()
        now += 120_000
        assertFalse(pin.tick())
        assertFalse(pin.tried(0, 6))
        assertNull(pin.number)
    }
}
