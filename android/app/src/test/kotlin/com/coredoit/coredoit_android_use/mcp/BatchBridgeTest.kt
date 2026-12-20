package com.coredoit.coredoit_android_use.mcp

import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.ActionConsent
import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.session.PrivateWindow
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Optional cross-runtime test: no Android hardware, Tailnet or user credentials. */
class BatchBridgeTest {
    private val script by lazy {
        generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .map { File(it, "tool/smoke/batch_wire.py") }.first { it.isFile }
    }

    @Test(timeout = 30000) fun separateLaunchSurfaceUsesOnlyApprovedPackages() {
        assumeTrue(System.getenv("COREDOIT_BATCH_WIRE") == "1")
        val port = testPort()
        val window = PrivateWindow("approved apps", false, minutes = 10, launchOnly = true) { 0L }
        assertNull(window.approve(repeatRead = true))
        val key = checkNotNull(window.approve())
        val foreground = java.util.concurrent.atomic.AtomicReference("outside.private")
        val opens = AtomicLong()
        val server = LocalMcpServer(null, launchSession = {
            val generation = checkNotNull(window.current())
            LaunchSession(mapOf("org.example.home" to "Reader Home", "org.example.reader" to "Reader"),
                { generation == window.current() }, window::remainingMs, foreground::get,
                { pkg -> opens.incrementAndGet(); foreground.set(pkg); Outcome("sent") },
                { window.endBatch(generation) })
        })
        server.startOn(port, window::authorize)
        try {
            val child = ProcessBuilder("python3", "-B", script.path, port.toString(), "launch")
                .redirectError(ProcessBuilder.Redirect.INHERIT).start()
            try {
                child.outputStream.bufferedWriter().use { it.write(key + "\n") }
                assertTrue(child.waitFor(20, TimeUnit.SECONDS))
                assertEquals(0, child.exitValue())
                assertEquals(1L, opens.get())
                assertFalse(window.open())
                LoopbackClient(port) { key }.rpc("tools/list", "{}", 401)
            } finally { child.destroyForcibly() }
        } finally { server.stop() }
    }

    @Test(timeout = 30000) fun collectionBatchDeduplicatesOneScrollAndEnds() {
        assumeTrue(System.getenv("COREDOIT_BATCH_WIRE") == "1")
        val port = testPort()
        val page = AtomicLong()
        val active = java.util.concurrent.atomic.AtomicBoolean(true)
        val ui = object : ScreenPort {
            override fun read() = Screen("org.example.reader", 1, page.get(), listOf(
                Node("0", "", "", listOf("scroll"), "0 0 90 100", "list")
            ) + List(4) { i ->
                Node("0.$i", "row-${i + page.get()}", "", emptyList(), "0 ${10*i} 10 ${10*i+10}", "row")
            }, false)
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
                check(allowed() && command.action == "scroll")
                page.incrementAndGet()
                return Outcome("sent")
            }
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val consent = ActionConsent({ 0L }) { "reader" }.apply { enable(true) }
        val engine = ControlEngine(ui, active::get, { false }, "org.example.reader",
            consent = consent, browse = true)
        val server = LocalMcpServer(engine, textOwner = { "reader" },
            batchCloser = { { active.compareAndSet(true, false) } })
        val key = java.util.UUID.randomUUID().toString()
        server.startOn(port) { active.get() && it == "Bearer $key" }
        try {
            val child = ProcessBuilder("python3", "-B", script.path, port.toString(), "collect")
                .redirectError(ProcessBuilder.Redirect.INHERIT).start()
            try {
                child.outputStream.bufferedWriter().use { it.write(key + "\n") }
                assertTrue(child.waitFor(20, TimeUnit.SECONDS))
                assertEquals(0, child.exitValue())
                assertEquals(1L, page.get())
                assertFalse(active.get())
                LoopbackClient(port) { key }.rpc("tools/list", "{}", 401)
            } finally { child.destroyForcibly() }
        } finally { server.stop() }
    }

    @Test(timeout = 60000) fun bridgeRenewsAndRevokesOnExplicitEndAndEof() {
        assumeTrue(System.getenv("COREDOIT_BATCH_WIRE") == "1")
        for (mode in listOf("read", "scroll")) {
            val now = AtomicLong()
            val port = testPort()
            val window = PrivateWindow("org.example.reader", false, scroll = mode == "scroll", clock = now::get)
            val opens = AtomicLong()
            val reads = AtomicLong()
            val screen = object : ScreenPort {
                override fun read() = Screen(window.target, 1, reads.incrementAndGet(), emptyList(), false)
                override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome =
                    error("observation only")
                override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
            }
            val server = LocalMcpServer(null, beginRead = window::beginRead,
                batchCloser = { window.current()?.let { g -> { window.endBatch(g) } } },
                sessionEngine = {
                    val g = checkNotNull(window.current())
                    ControlEngine(screen, { window.current() == g }, { false }, window.target,
                        taskRemaining = window::remainingMs, repeatRead = window::repeatAllowed,
                        standbyRemaining = window::standbyMs, scrollOnly = window.scroll)
                })
            server.startOn(port, window::authorize)
            try {
                val ticket = checkNotNull(window.prepareOpen(window.revision()) { opens.incrementAndGet() })
                val grant = checkNotNull(window.approve(ticket, repeatRead = true))
                val child = ProcessBuilder("python3", "-B", script.path, port.toString(), mode)
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start()
                try {
                    val input = child.outputStream.bufferedWriter()
                    input.write(grant + "\n")
                    input.flush()
                    assertEquals("before-expiry", child.inputStream.bufferedReader().readLine())
                    assertEquals(2L, reads.get())
                    now.set(600001)
                    input.write("advance\n")
                    input.close()
                    assertTrue(child.waitFor(15, TimeUnit.SECONDS))
                    assertEquals(0, child.exitValue())
                    assertEquals(3L, reads.get())
                    assertEquals(1L, opens.get())
                    assertFalse(window.open())
                    LoopbackClient(port) { grant }.rpc("tools/list", "{}", 401)
                } finally {
                    child.destroyForcibly()
                }
            } finally {
                server.stop()
            }
        }
    }
}
