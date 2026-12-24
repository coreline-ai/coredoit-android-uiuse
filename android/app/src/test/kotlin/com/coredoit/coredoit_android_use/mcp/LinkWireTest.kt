package com.coredoit.coredoit_android_use.mcp

import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.network.Link
import com.coredoit.coredoit_android_use.network.LinkOwner
import com.coredoit.coredoit_android_use.network.Welcome
import com.coredoit.coredoit_android_use.session.*
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A session as ControlApplication wires it for computers in the owner's Wi-Fi, without Android. */
private class Tablet {
    val linked = LinkedComputers(MemoryStore(), System::currentTimeMillis) { System.nanoTime() / 1_000_000 }
    @Volatile var live = true
    @Volatile var once = false
    var tries = LinkedBlockingQueue<Pair<Int, Int>>()
    val access = SessionAccess({ linked.active(it) })
    val proof = BridgeProof { live }
    private fun credential(): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(16).also(java.security.SecureRandom()::nextBytes))
    private val screen = object : ScreenPort {
        override fun read() = Screen("org.example.reader", 1, 1, emptyList(), false)
        override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome = error("read only")
        override fun awaitChange(revision: Long, timeoutMs: Long) = Unit
    }
    val server = LocalMcpServer(ControlEngine(screen, { live }, { false }, "org.example.reader", "Reader"), proof = proof,
        link = { key, header -> live && access.acceptsLink(key, header) })

    val owner = object : LinkOwner {
        override fun welcome(key: String): Welcome {
            val computer = linked.find(key)?.takeIf { live } ?: return Welcome(Welcome.NO_SESSION)
            val held = access.join(key, computer.id, computer.name, ::credential) {} ?: return Welcome(Welcome.HELD)
            return Welcome(Welcome.READY, "session-1", held.credential)
        }
        override fun paired(key: String, name: String) =
            LinkOwner.Paired(if (linked.add(key, name, once) == LinkedComputers.Kept.FULL) "full" else "", once)
        override fun tried(left: Int, all: Int) { tries += left to all }
    }
}

class LinkWireTest {
    @get:Rule val folder = TemporaryFolder()
    private val port = testPort()
    private val tablet = Tablet()
    private val init = """{"protocolVersion":"2025-11-25","clientInfo":{"name":"test","version":"1"},"capabilities":{}}"""
    private val children = mutableListOf<Process>()

    @After fun close() {
        children.forEach { it.destroyForcibly() }
        tablet.server.stop()
    }

    private fun post(link: List<String>, token: String?): Int {
        val http = URL("http://127.0.0.1:$port/mcp").openConnection() as HttpURLConnection
        try {
            http.requestMethod = "POST"
            http.doOutput = true
            http.setRequestProperty("Origin", "http://127.0.0.1:$port")
            http.setRequestProperty("Content-Type", "application/json")
            http.setRequestProperty("Accept", "application/json, text/event-stream")
            token?.let { http.setRequestProperty("Authorization", "Bearer $it") }
            link.forEach { http.addRequestProperty(LocalMcpServer.LINK, it) }
            http.outputStream.use { it.write("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":$init}""".toByteArray()) }
            return http.responseCode
        } finally { http.disconnect() }
    }

    private fun mark(key: String, signer: BridgeProof = tablet.proof) = "$key.${signed(signer.encodedKey(), "link.$key")}"

    @Test(timeout = 60000) fun aGrantCountsOnlyInAConnectionThatProvedTheKey() {
        // What a program with the plain token may do is another question than what a computer may.
        tablet.server.startOn(port) { it == "Bearer local" && tablet.access.wireless == null }
        val mac = peer('m')
        val other = peer('o')
        for (key in listOf(mac, other)) tablet.linked.add(key, "Mac", once = false)
        assertEquals(200, post(emptyList(), "local"))
        assertEquals(401, post(listOf(mark(mac)), "local"))
        val early = tablet.owner.welcome(mac).grant
        assertEquals("nobody used it yet", Welcome.READY, tablet.owner.welcome(other).state)
        assertEquals(401, post(listOf(mark(mac)), early))
        val grant = tablet.owner.welcome(mac).grant
        assertEquals(200, post(listOf(mark(mac)), grant))
        assertEquals(Welcome.HELD, tablet.owner.welcome(other).state)
        for ((why, code) in mapOf(
            "no mark" to post(emptyList(), grant),
            "the plain token while a computer is connected" to post(emptyList(), "local"),
            "another computer" to post(listOf(mark(other)), grant),
            "no grant" to post(listOf(mark(mac)), null),
            "another grant" to post(listOf(mark(mac)), grant + "x"),
            "a mark nobody signed" to post(listOf("$mac.${"A".repeat(43)}"), grant),
            "a mark of another process" to post(listOf(mark(mac, BridgeProof())), grant),
            "two marks" to post(listOf(mark(mac), mark(mac)), grant),
            "nonsense" to post(listOf("x"), grant),
            "an empty mark" to post(listOf(""), grant),
        )) assertEquals(why, 401, code)
        tablet.linked.remove(tablet.linked.find(mac)!!.id!!)
        assertEquals("removed", 401, post(listOf(mark(mac)), grant))
        tablet.live = false
        assertEquals("over", 401, post(listOf(mark(mac)), grant))
    }

    private class Program(val process: Process) {
        val lines = LinkedBlockingQueue<String>()
        init { thread(isDaemon = true) { runCatching { process.inputStream.bufferedReader().forEachLine(lines::add) } } }
        fun say(line: String) { process.outputStream.write((line + "\n").toByteArray()); process.outputStream.flush() }
        fun hear(vararg words: String): String {
            val end = System.nanoTime() + 20_000_000_000
            val heard = mutableListOf<String>()
            while (true) {
                val line = lines.poll(end - System.nanoTime(), TimeUnit.NANOSECONDS) ?: error("${words.toList()} not in $heard")
                heard += line
                if (words.all { it in line }) return line
            }
        }
    }

    private fun run(vararg command: String) = Program(ProcessBuilder(*command)
        .redirectError(ProcessBuilder.Redirect.INHERIT).start().also(children::add))

    private fun open(relay: String, mode: Link.Mode, address: String): Link {
        val link = Link(ProcessBuilder(relay, "--link").start().also(children::add), tablet.owner) {}
        link.start(mode, tablet.proof.encodedKey(), Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 }), "1.0", "거실 태블릿")
        link.computers(tablet.linked.keys())
        link.wifi(address)
        val end = System.nanoTime() + 5_000_000_000
        while (link.view.state != "open") {
            check(System.nanoTime() < end) { "still ${link.view}" }
            Thread.sleep(10)
        }
        return link
    }

    /** The app's server, the program inside the APK built for this computer, and what runs on the Mac. No Android. */
    @Test(timeout = 400000) fun threeRuntimesPairOnceAndConnectWithoutANumber() {
        assumeTrue(System.getenv("COREDOIT_BATCH_WIRE") == "1")
        val root = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }.first { File(it, "network/go.mod").isFile }
        val here = NetworkInterface.getNetworkInterfaces().asSequence().flatMap { it.interfaceAddresses }
            .firstOrNull { (it.address as? Inet4Address)?.isSiteLocalAddress == true }
            ?.let { "${it.address.hostAddress}/${it.networkPrefixLength}" }
        assumeTrue("needs a private network address", here != null)
        val bin = folder.newFolder("bin").path
        assertEquals(0, ProcessBuilder("go", "build", "-o", "$bin/", ".", "./cmd/...").directory(File(root, "network"))
            .redirectError(ProcessBuilder.Redirect.INHERIT).start().waitFor())
        val relay = "$bin/network"
        // The relay reaches the app at its fixed address only.
        tablet.server.startOn(8787) { false }
        fun pair(state: String, number: String, address: String): Program {
            val tool = run("$bin/coredoit-pair", "-state", state, "-addr", address, "-name", "서재 Mac")
            tool.say(number)
            assertTrue(tool.process.waitFor(20, TimeUnit.SECONDS))
            return tool
        }
        // A socket's path has to be short.
        val mac = File("/tmp", "cdw-${System.nanoTime()}")
        val stranger = File(mac.path + "-b")
        try {
            var link = open(relay, Link.Mode.PAIR, here!!)
            var address = link.view.address!!
            link.pin("482913")
            assertNotEquals(0, pair(mac.path, "482914", address).process.exitValue())
            assertEquals(2 to 8, tablet.tries.poll(3, TimeUnit.SECONDS))
            assertEquals(0, pair(mac.path, "482 913", address).process.exitValue())
            assertEquals("서재 Mac", tablet.linked.list().single().name)
            assertNotEquals("used up", 0, pair(stranger.path, "482913", address).process.exitValue())
            link.close()

            link = open(relay, Link.Mode.SESSION, here)
            address = link.view.address!!
            val began = System.nanoTime()
            val engine = run("$bin/coredoit-pair", "-state", mac.path, "-addr", address, "run")
            engine.hear("\"state\":\"connected\"")
            println("connected in ${(System.nanoTime() - began) / 1_000_000} ms")
            val ai = run("$bin/coredoit-mcp", "-socket", "${mac.path}/run/mcp.sock")
            ai.say("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":$init}""")
            ai.hear("\"id\":1", "\"result\"")
            ai.say("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
            ai.say("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"android_connect","arguments":{}}}""")
            val connected = ai.hear("\"id\":2")
            assertTrue(connected, "org.example.reader" in connected && "\"isError\":true" !in connected)
            // Android may end the relay at any time. The session and the grant are not in there.
            link.close()
            link = open(relay, Link.Mode.SESSION, here)
            assertEquals("asked for first, so it is the same again", address, link.view.address)
            ai.say("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"android_screen","arguments":{}}}""")
            val looked = ai.hear("\"id\":3")
            assertTrue(looked, "snapshotId" in looked && "\"isError\":true" !in looked)

            // One that was never paired, although it knows the device and the address.
            stranger.mkdirs()
            File(mac, "device.json").copyTo(File(stranger, "device.json"))
            run("$bin/coredoit-pair", "-state", stranger.path, "-addr", address, "run").hear("\"state\":\"not_saved\"")

            tablet.linked.clear()
            link.computers(tablet.linked.keys())
            engine.say("""{"op":"check"}""")
            engine.hear("\"state\":\"not_saved\"")
            link.close()
        } finally {
            mac.deleteRecursively()
            stranger.deleteRecursively()
        }
    }
}
