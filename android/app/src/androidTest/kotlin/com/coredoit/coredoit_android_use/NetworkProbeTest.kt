package com.coredoit.coredoit_android_use

import androidx.test.platform.app.InstrumentationRegistry
import com.coredoit.coredoit_android_use.network.OfflineNetworkProbe
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import com.coredoit.coredoit_android_use.session.BridgeProof
import com.coredoit.coredoit_android_use.mcp.LocalMcpServer
import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.access.AndroidScreenPort
import com.coredoit.coredoit_android_use.network.Tailnet
import java.io.File
import java.util.concurrent.TimeUnit

class NetworkProbeTest {
    @Test fun bridgeRequiresSessionKey() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("networkProbe") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.applicationInfo.nativeLibraryDir, "libcoredoit_tsnet.so")
        val proof = BridgeProof()
        val engine = ControlEngine(AndroidScreenPort("com.coredoit.fixture"), { false }, { false }, "com.coredoit.fixture", "Coredoit Fixture")
        val server = LocalMcpServer(engine, proof = proof)
        fun verify(key: BridgeProof): String {
            val p = ProcessBuilder(file.path, "--bridge-test").start()
            try {
                p.outputStream.bufferedWriter().use { it.write(key.encodedKey() + "\n") }
                check(p.waitFor(10, TimeUnit.SECONDS))
                return p.inputStream.bufferedReader().use { it.readText().trim() }
            } finally {
                if (p.isAlive) p.destroyForcibly()
            }
        }
        server.start { false }
        try {
            assertEquals("VERIFIED", verify(proof))
            assertEquals("ERROR bridge", verify(BridgeProof()))
        } finally {
            server.stop()
        }
        assertEquals("ERROR bridge", verify(proof))
    }

    @Test fun requestLoginWithoutEnrolling() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("loginProbe") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.applicationInfo.nativeLibraryDir, "libcoredoit_tsnet.so")
        val dir = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "login-probe").toFile()
        val net = Tailnet(file, dir)
        try {
            net.start(BridgeProof().encodedKey())
            val deadline = android.os.SystemClock.elapsedRealtime() + 40000
            while (net.view.state == "starting" && android.os.SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(250)
            }
            assertEquals("login", net.view.state)
            check(net.loginUrl().isNotEmpty() && net.view.url == null)
        } finally {
            net.stop()
            net.forget()
            check(!net.running && !dir.exists())
        }
    }

    @Test fun offlineProbeCanRestart() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("networkProbe") == "true")
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        repeat(2) {
            assertEquals(
                "offline os=android arch=arm64 go=go1.27.5 tailscale.com=v1.106.7",
                OfflineNetworkProbe.run(target)
            )
        }
    }
}
