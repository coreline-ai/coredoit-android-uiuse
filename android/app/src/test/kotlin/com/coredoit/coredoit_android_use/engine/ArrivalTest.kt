package com.coredoit.coredoit_android_use.engine

import com.coredoit.coredoit_android_use.engine.contract.*
import org.junit.Assert.*
import org.junit.Test

/** What a sent launch or navigation reports about the screen it left in front. */
class ArrivalTest {
    private val target = "com.coredoit.fixture"
    private fun page(window: Int, text: String, keyboard: String? = null) = Screen(target, window, 1L,
        listOf(Node("0", text, "", listOf("click"), "0 0 10 10", "")), false, keyboard)
    private val list = page(1, "목록")
    private val detail = page(2, "상세")
    private var readable = true
    private var writable = true
    private val sent = mutableListOf<String>()
    private var reads = 0
    /** The front window by the number of reads since the command. Refuses with the codes of the device port. */
    private var front: (Int) -> Screen = { detail }
    private var answer = Outcome("sent")
    private val port = object : ScreenPort {
        override fun read() = if (sent.isEmpty()) detail else front(++reads)
        override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
            if (!allowed()) return Outcome("not_sent", "unauthorized")
            sent.add(command.action)
            return Outcome("sent")
        }
        override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
    }
    private val commands = object : AppCommands {
        override fun open() = answer.also { sent.add("open") }
        override fun back() = answer.also { sent.add("back") }
        override fun home() = answer.also { sent.add("home") }
    }
    private val engine = ControlEngine(port, { readable }, { writable }, target, commands = commands)
    private var arrivals = 0
    private var elapsed = 0L

    private fun arrive(send: ControlEngine.((ControlEngine.Arrival) -> Unit) -> Outcome): ControlEngine.Arrival {
        var seen: ControlEngine.Arrival? = null
        val start = System.nanoTime()
        assertEquals("sent", engine.send { arrivals++; seen = it }.outcome)
        elapsed = (System.nanoTime() - start) / 1_000_000L
        assertEquals(1, arrivals)
        assertEquals("one command, whatever was seen after it", 1, sent.size)
        return checkNotNull(seen)
    }
    private fun back() = engine.screen().snapshotId.let { id -> arrive { navigate(id, home = false, arrived = it) } }
    private fun home() = engine.screen().snapshotId.let { id -> arrive { navigate(id, home = true, arrived = it) } }
    private fun open() = arrive { openApp(target, it) }
    private fun refuse(code: String): Nothing = throw Refused(code)
    private fun assertAway(code: String, seen: ControlEngine.Arrival) =
        assertEquals(ControlEngine.Arrival(reason = code), seen)

    @Test fun backInsideTheAppWaitsOutTheMoveAndReturnsAUsableScreen() {
        // The old page is still in front, then other windows pass by, then the new page stays.
        front = { n -> when {
            n <= 2 -> detail
            n == 3 -> refuse("ambiguous_window")
            n <= 5 -> refuse("wrong_target")
            n == 6 -> refuse("no_screen")
            else -> list
        } }
        val seen = back()
        assertNull(seen.reason)
        val change = checkNotNull(seen.change)
        assertTrue(change.treeChanged && change.windowChanged)
        assertEquals(listOf("목록"), change.changedText)
        assertEquals(1, checkNotNull(seen.snapshot).screen.windowId)
        assertEquals("sent", engine.execute(Command("click", seen.snapshot.snapshotId, "0")).outcome)
        assertEquals(listOf("back", "click"), sent)
    }

    @Test fun backThatOnlyHidesTheKeyboardOrChangesNothingIsReadyToo() {
        front = { detail }
        val same = back()
        assertEquals(false, same.change?.treeChanged)
        assertEquals(emptyList<String>(), same.change?.changedText)
        // An unchanged page is believed later than a new one: the move may not have begun yet.
        assertTrue("$elapsed", elapsed >= 700)
        sent.clear(); arrivals = 0; reads = 0
        front = { n -> if (n == 1) page(2, "상세", "0 5 10 10") else detail }
        val hidden = back()
        assertNull(hidden.snapshot?.screen?.keyboard)
        assertEquals(false, hidden.change?.windowChanged)
    }

    @Test fun backOutOfTheAppEndsWithoutAScreen() {
        front = { n -> if (n <= 2) detail else refuse("wrong_target") }
        assertAway("wrong_target", back())
        assertTrue("$elapsed", elapsed >= 500)
        assertTrue("$reads", reads <= 20)
        // Nothing was published, so no earlier reference works either.
        assertEquals("stale_snapshot", engine.execute(Command("click", "old", "0")).errorCode)
        assertEquals(listOf("back"), sent)
    }

    @Test fun homeEndsAtTheFirstSightOfAnotherApp() {
        front = { n -> if (n <= 2) detail else refuse("wrong_target") }
        assertAway("wrong_target", home())
        assertEquals(3, reads)
    }

    @Test fun homeNeverTakesTheLeavingPageForAnArrival() {
        // The page changes while it goes away, long enough to look steady.
        front = { n -> if (n <= 10) list else refuse("wrong_target") }
        assertAway("wrong_target", home())
        assertEquals(11, reads)
        // Only an app that is still in front at the end is reported as readable.
        sent.clear(); arrivals = 0; reads = 0
        front = { detail }
        assertEquals(false, home().change?.treeChanged)
        assertTrue("$elapsed", elapsed >= 1000)
    }

    @Test fun launchReportsOnlyTheScreenWithoutAComparison() {
        front = { n -> if (n <= 4) refuse(if (n < 3) "wrong_target" else "obscured_window") else list }
        val seen = open()
        assertEquals("목록", seen.snapshot?.screen?.nodes?.single()?.text)
        assertNull(seen.change)
        assertNull(seen.reason)
        assertEquals("sent", engine.execute(Command("click", checkNotNull(seen.snapshot).snapshotId, "0")).outcome)
    }

    @Test fun launchThatNeverComesUpIsStillSentOnce() {
        front = { refuse("wrong_target") }
        assertAway("wrong_target", open())
        assertTrue("$elapsed", elapsed in 4000..7000)
        assertEquals(listOf("open"), sent)
        assertEquals("wrong_target", assertThrows(Refused::class.java) { engine.screen() }.code)
    }

    @Test fun aScreenThatOpensAndClosesAgainIsNotReady() {
        sent.add("switch")
        // The app reopens its first page again and again: always readable for a moment, never the same window.
        front = { n -> if (n % 3 == 0) refuse("no_screen") else page(n, "첫 화면") }
        assertAway("no_screen", engine.observeArrival(600))
        front = { n -> page(n, "첫 화면") }
        assertAway("stale_snapshot", engine.observeArrival(600))
        // The same window with a gap in between starts over.
        front = { n -> if (n % 3 == 0) refuse("wrong_target") else list }
        assertAway("wrong_target", engine.observeArrival(600))
        // Read once or twice, then gone for good.
        reads = 0
        front = { n -> if (n <= 2) list else refuse("no_screen") }
        assertAway("no_screen", engine.observeArrival(600))
    }

    @Test fun aLateOrLivelyScreenStillCounts() {
        sent.add("switch")
        val start = System.nanoTime()
        fun ms() = (System.nanoTime() - start) / 1_000_000L
        // Came up just before the limit.
        front = { if (ms() < 250) refuse("no_screen") else list }
        assertNotNull(engine.observeArrival(300).snapshot)
        // A clock or video changes the content all the time, the window stays. Torn reads are part of that.
        front = { n -> if (n % 7 == 0) refuse("stale_snapshot") else page(1, "$n") }
        assertNotNull(engine.observeArrival(1500).snapshot)
    }

    @Test fun revocationEndsTheWaitAtOnceAndTheCommandStaysSent() {
        front = { n -> if (n == 3) readable = false; refuse("no_screen") }
        assertAway("cancelled", open())
        assertEquals(3, reads)
        assertTrue("$elapsed", elapsed < 3000)
        readable = true; sent.clear(); arrivals = 0; reads = 0
        front = { n -> if (n == 2) Thread.currentThread().interrupt(); list }
        val seen = open()
        assertTrue(Thread.interrupted())
        assertAway("cancelled", seen)
        // Any other refusal is not a passing state.
        sent.clear(); arrivals = 0; reads = 0
        front = { refuse("not_allowed") }
        assertAway("not_allowed", open())
        assertEquals(1, reads)
    }

    @Test fun nothingIsReportedUnlessTheCommandWasSent() {
        val never: (ControlEngine.Arrival) -> Unit = { fail("reported $it") }
        val id = engine.screen().snapshotId
        assertEquals("blocked_app", engine.openApp("other", never).errorCode)
        assertEquals("stale_snapshot", engine.navigate("old", home = false, arrived = never).errorCode)
        writable = false
        assertEquals("read_only", engine.openApp(target, never).errorCode)
        assertEquals("read_only", engine.navigate(id, home = true, arrived = never).errorCode)
        assertTrue(sent.isEmpty())
        writable = true
        answer = Outcome("not_sent", "cancelled")
        assertEquals("cancelled", engine.openApp(target, never).errorCode)
        answer = Outcome("unknown", "navigation_failed")
        front = { detail }
        assertEquals("unknown", engine.navigate(engine.screen().snapshotId, home = false, arrived = never).outcome)
        assertEquals(listOf("open", "back"), sent)
    }

    @Test fun waitingForApprovalReportsNothing() {
        val gate = ActionConsent({ 0L }) { "token" }
        gate.enable(true)
        var launches = 0
        val asking = ControlEngine(port, { true }, { false }, target, commands = commands, consent = gate,
            approvedLaunch = { launches++; Outcome("sent") })
        assertEquals("pending_approval", asking.openApp(target) { fail("reported $it") }.outcome)
        assertEquals(0, launches)
        val item = checkNotNull(gate.decide(checkNotNull(gate.pending()).id, true))
        assertEquals("sent", asking.deliver(item).outcome)
        assertEquals("sent", asking.actionStatus())
        assertEquals(1, launches)
        assertTrue(sent.isEmpty())
    }
}
