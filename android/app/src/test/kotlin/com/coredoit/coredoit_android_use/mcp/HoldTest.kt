package com.coredoit.coredoit_android_use.mcp

import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.session.ActivityLog
import com.coredoit.coredoit_android_use.session.SessionManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** The owner holds a session, or its app is not in front: what the caller is told and that nothing gets through. */
class HoldTest {
    private val target = "com.coredoit.fixture"
    private val grants = SessionManager({ it == target }) { 0L }
    @Volatile private var held = false
    @Volatile private var away = false
    @Volatile private var reads = 0
    /** How many reads a notification panel still covers the app. */
    @Volatile private var covered = 0
    @Volatile private var sent = 0
    @Volatile private var onPerform: (() -> Unit)? = null
    private var opened = 0

    private val port = object : ScreenPort {
        override fun read(): Screen {
            reads++
            if (away) throw Refused("wrong_target")
            if (covered > 0) { covered--; throw Refused("ambiguous_window") }
            return Screen(target, 1, 1, listOf(Node("0", "일", "", listOf("click"), "0 0 10 10", ""),
                Node("1", "이", "", listOf("click", "type"), "0 10 10 20", "")), false)
        }
        override fun inFront() = !away
        override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
            onPerform?.invoke()
            if (!allowed()) return Outcome("not_sent", "cancelled")
            sent++
            return Outcome("sent")
        }
        override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
    }
    private val commands = object : AppCommands {
        override fun open(): Outcome { opened++; away = false; return Outcome("sent") }
        override fun back() = Outcome("sent")
        override fun home() = Outcome("sent")
    }
    private val engine = ControlEngine(port, { grants.active }, { grants.control }, target, commands = commands, held = { held })

    private fun wire(block: (LoopbackClient) -> Unit) {
        val at = testPort()
        val client = LoopbackClient(at) { grants.token }
        val server = LocalMcpServer(engine, ActivityLog())
        grants.start(target, true)
        server.startOn(at, grants::authorize)
        try {
            client.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}""")
            client.rpc("notifications/initialized", "{}", 202)
            block(client)
        } finally {
            grants.stop()
            server.stop()
        }
    }

    @Test fun aHeldSessionReadsAndSendsNothingButSaysSo() = wire { client ->
        val id = client.call("screen")["snapshotId"]
        held = true
        val before = reads
        for ((name, args) in listOf("click" to """{"snapshotId":$id,"nodeId":"0"}""", "type" to """{"snapshotId":$id,"nodeId":"1","text":"a"}""",
            "open_app" to """{"package":"$target"}""", "back" to """{"snapshotId":$id}""", "home" to """{"snapshotId":$id}""")) {
            val answer = client.call(name, args)
            assertEquals(name, listOf("not_sent", "paused", "android_screen"),
                listOf("outcome", "errorCode", "next").map { answer.getValue(it).jsonPrimitive.content })
        }
        for ((name, args) in listOf("find" to """{"text":"일"}""", "wait" to """{"text":"일"}""", "list_apps" to "{}"))
            assertEquals(name, JsonPrimitive("paused"), client.call(name, args)["errorCode"])
        assertEquals(listOf(before, 0, 0), listOf(reads, sent, opened))
        // The permission is still there, so this is not mistaken for an ended session.
        val status = client.call("status")
        assertEquals(JsonPrimitive(true), status["paused"])
        assertEquals(JsonPrimitive(true), status["canControl"])
        assertNull(status["appInFront"])

        held = false
        assertNull(client.call("status")["paused"])
        // Nothing used up the screen the caller knew, and it is still exactly that screen.
        assertEquals(JsonPrimitive("sent"), client.call("click", """{"snapshotId":$id,"nodeId":"0"}""")["outcome"])
        assertEquals(1, sent)
    }

    @Test fun onlyALookWaitsForTheOwner() = wire { client ->
        held = true
        val look = CompletableFuture.supplyAsync { client.call("screen") }
        Thread.sleep(400)
        assertFalse(look.isDone)
        assertEquals(0, reads)
        held = false
        assertNotNull(look.get(3, TimeUnit.SECONDS)["snapshotId"])
        assertEquals(0, sent)
    }

    @Test fun aLookWaitsForThePanelTheOwnerAnsweredFrom() = wire { client ->
        held = true
        val look = CompletableFuture.supplyAsync { client.call("screen") }
        Thread.sleep(300)
        covered = 3
        held = false
        assertNotNull(look.get(3, TimeUnit.SECONDS)["snapshotId"])
        // Only after a hold: at any other time the caller is told at once what covers the app.
        covered = 1
        assertEquals(JsonPrimitive("ambiguous_window"), client.call("screen")["errorCode"])
    }

    @Test fun aRowOfClicksStopsWhereTheOwnerHoldsIt() {
        grants.start(target, true)
        val id = engine.screen().snapshotId
        // Held while the third click is on its way: the last check before sending refuses it.
        onPerform = { if (sent == 2) held = true }
        val run = engine.clickSequence(id, List(5) { "0" })
        assertEquals(listOf(2, "paused", null), listOf(run.clicked, run.stopped, run.settled))
        assertEquals(2, sent)
        grants.stop()
    }

    @Test fun aSingleClickHeldAtTheLastMomentIsNotSent() {
        grants.start(target, true)
        val id = engine.screen().snapshotId
        onPerform = { held = true }
        assertEquals(Outcome("not_sent", "paused"), engine.execute(Command("click", id, "0")))
        assertEquals(0, sent)
        assertFalse(engine.actionLease()())
        grants.stop()
    }

    @Test fun anAppThatIsNotInFrontPointsToOpeningIt() = wire { client ->
        assertNull(client.call("status")["appInFront"])
        away = true
        assertEquals(JsonPrimitive(false), client.call("status")["appInFront"])
        val refused = client.call("screen")
        assertEquals(listOf("wrong_target", "android_open_app"), listOf("errorCode", "next").map { refused.getValue(it).jsonPrimitive.content })
        assertEquals(JsonPrimitive("sent"), client.call("open_app", """{"package":"$target"}""")["outcome"])
        assertNull(client.call("status")["appInFront"])
        // Other refusals say nothing about what comes next.
        assertNull(client.call("find", """{"text":""}""")["next"])
    }
}
