package com.coredoit.coredoit_android_use.mcp

import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.*
import org.junit.Test

class TakenPortTest {
    /** Any app on the device can hold the port. The session does not start then, and this app must not die of it. */
    @Test(timeout = 20000) fun aTakenPortIsAFailedStartAndNothingElse() {
        val screen = object : ScreenPort {
            override fun read() = Screen("org.example.reader", 1, 1, emptyList(), false)
            override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome = error("read only")
            override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
        }
        val server = LocalMcpServer(ControlEngine(screen, { true }, { false }, "org.example.reader", "Reader"))
        val loose = CopyOnWriteArrayList<Throwable>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        // On Android this handler ends the process, and the accessibility service with it.
        Thread.setDefaultUncaughtExceptionHandler { _, e -> loose += e }
        try {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { other ->
                assertThrows(Throwable::class.java) { server.startOn(other.localPort) { true } }
                assertFalse(server.running)
                Thread.sleep(500)
            }
            assertEquals(emptyList<Throwable>(), loose.toList())
            // The same server starts once the port is free.
            server.startOn(testPort()) { true }
            assertTrue(server.running)
        } finally {
            server.stop()
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }
}
