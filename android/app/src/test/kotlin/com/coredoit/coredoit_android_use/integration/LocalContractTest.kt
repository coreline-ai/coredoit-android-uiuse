package com.coredoit.coredoit_android_use.integration

import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import org.junit.Assert.*
import org.junit.Test

class LocalContractTest {
    private var revision = 0L
    private var live = true
    private fun engine() = ControlEngine(object : ScreenPort {
        override fun read() = Screen("fixture", 2, revision, emptyList(), false)
        override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome = error("unexpected")
        override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
    }, { live }, { false }, target = "fixture")

    @Test fun captureRequiresSingleUseSnapshotAndCurrentSession() {
        val first = engine()
        val snapshot = first.screen()
        assertEquals(snapshot, first.consumeForCapture(snapshot.snapshotId))
        assertEquals("stale_snapshot", assertThrows(Refused::class.java) {
            first.consumeForCapture(snapshot.snapshotId)
        }.code)
        val next = first.screen()
        assertThrows(Refused::class.java) { engine().consumeForCapture(next.snapshotId) }
        live = false
        assertEquals("cancelled", assertThrows(Refused::class.java) {
            first.consumeForCapture(next.snapshotId)
        }.code)
    }

    @Test fun contentChangeRejectsCapture() {
        val current = engine()
        val before = current.screen()
        revision++
        assertEquals("stale_snapshot", assertThrows(Refused::class.java) {
            current.consumeForCapture(before.snapshotId)
        }.code)
    }
}
