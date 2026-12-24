package com.coredoit.coredoit_android_use.network

import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class LinkTest {
    private class Child : Process() {
        val news = PipedOutputStream()
        private val output = PipedInputStream(news)
        private val orders = PipedOutputStream()
        val heard = PipedInputStream(orders, 1 shl 16).bufferedReader()
        @Volatile var alive = true
        override fun getOutputStream(): OutputStream = orders
        override fun getInputStream(): InputStream = output
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun waitFor() = 0
        override fun exitValue() = 0
        override fun destroy() { alive = false; runCatching { news.close() } }
        override fun isAlive() = alive
        fun say(line: String) { news.write((line + "\n").toByteArray()); news.flush() }
        fun next(): JsonObject = Json.parseToJsonElement(heard.readLine()).jsonObject
    }

    private companion object { const val LOGIN = "https://login.tailscale.com/a/abc123" }

    private val child = Child()
    private val views = LinkedBlockingQueue<Link.View>()
    private val ways = LinkedBlockingQueue<Outside>()
    private val ended = CountDownLatch(1)
    private var trouble = false
    private val owner = object : LinkOwner {
        override fun welcome(key: String) = if (trouble) error("disk") else Welcome(Welcome.READY, "s-1", "g-$key")
        override fun paired(key: String, name: String) = LinkOwner.Paired(if (name == "넷째") "full" else "", once = name == "손님")
        override fun changed(view: Link.View) { views += view }
        override fun ask(key: String, on: Boolean, renew: Boolean) = when {
            trouble -> error("disk")
            renew -> Outside("login", LOGIN)
            on -> Outside("on", null, "100.64.0.7:28471", "me@example.com", 1800000000)
            else -> Outside("off")
        }
        override fun outside(view: Outside) { ways += view }
    }
    private val link = Link(child, owner) { ended.countDown() }

    private fun view() = views.poll(3, TimeUnit.SECONDS)

    private fun begin() {
        link.start(Link.Mode.SESSION, "proof", "seed", "1.0", "거실 \"태블릿\"\n")
        assertEquals("""{"op":"start","mode":"session","proof":"proof","seed":"seed","app":"1.0","name":"거실 \"태블릿\"\n"}""", child.next().toString())
    }

    @Test(timeout = 10000) fun ordersAndAnswersAreOneLineEach() {
        begin()
        link.wifi("192.168.0.5/24")
        link.wifi(null)
        link.computers(listOf("a", "b"))
        link.pin("012345")
        link.pin(null)
        assertEquals(listOf("""{"op":"wifi","addr":"192.168.0.5/24"}""", """{"op":"wifi","addr":""}""",
            """{"op":"computers","keys":["a","b"]}""", """{"op":"pin","pin":"012345"}""", """{"op":"pin","pin":""}"""),
            List(5) { child.next().toString() })
        child.say("""{"event":"ready","key":"k","left":0,"all":0}""")
        child.say("""{"event":"wifi","addr":"192.168.0.5:28471","left":0,"all":0}""")
        assertEquals(Link.View("open", "192.168.0.5:28471"), view())
        child.say("""{"event":"wifi","left":0,"all":0}""")
        assertEquals(Link.View("no_wifi"), view())
        child.say("""{"event":"wifi","code":"address","left":0,"all":0}""")
        assertEquals(Link.View("failed"), view())
        child.say("""{"event":"hello","id":7,"key":"mac","left":0,"all":0}""")
        assertEquals("""{"op":"welcome","id":7,"state":"ready","session":"s-1","grant":"g-mac","outside":""}""", child.next().toString())
        // An app in trouble lets nobody in.
        trouble = true
        child.say("""{"event":"hello","id":8,"key":"mac","left":0,"all":0}""")
        assertEquals("""{"op":"welcome","id":8,"state":"no_session","session":"","grant":"","outside":""}""", child.next().toString())
        for ((name, answer) in mapOf("Mac" to """"error":"","once":false""", "손님" to """"error":"","once":true""", "넷째" to """"error":"full","once":false""")) {
            child.say("""{"event":"paired","id":9,"key":"mac","name":"$name","left":0,"all":0}""")
            assertEquals("""{"op":"saved","id":9,$answer}""", child.next().toString())
        }
        assertTrue(link.running)
        link.close()
        assertFalse(link.running)
        assertFalse("its own end is no failure", ended.await(200, TimeUnit.MILLISECONDS))
        assertNull(views.poll())
    }

    @Test(timeout = 10000) fun theWayOutsideIsAskedForAndTold() {
        begin()
        child.say("""{"event":"ask","id":3,"key":"mac","on":true,"left":0,"all":0}""")
        assertEquals("""{"op":"outside","id":3,"state":"on","url":"","addr":"100.64.0.7:28471","account":"me@example.com","expires":1800000000}""",
            child.next().toString())
        child.say("""{"event":"ask","id":4,"key":"mac","renew":true,"left":0,"all":0}""")
        assertEquals("""{"op":"outside","id":4,"state":"login","url":"$LOGIN","addr":"","account":"","expires":0}""", child.next().toString())
        child.say("""{"event":"ask","id":5,"key":"mac","left":0,"all":0}""")
        assertEquals("""{"op":"outside","id":5,"state":"off","url":"","addr":"","account":"","expires":0}""", child.next().toString())
        trouble = true
        child.say("""{"event":"ask","id":6,"key":"mac","on":true,"left":0,"all":0}""")
        assertEquals("""{"op":"outside","id":6,"state":"failed","url":"","addr":"","account":"","expires":0}""", child.next().toString())
        link.renew()
        assertEquals("""{"op":"renew"}""", child.next().toString())
        child.say("""{"event":"outside","state":"login","url":"$LOGIN","left":0,"all":0}""")
        assertEquals(Outside("login", LOGIN), ways.poll(3, TimeUnit.SECONDS))
        // Nothing but a login page of Tailscale is ever opened.
        child.say("""{"event":"outside","state":"login","url":"https://login.tailscale.com.example.org/a/1","left":0,"all":0}""")
        assertEquals(Outside("login"), ways.poll(3, TimeUnit.SECONDS))
        child.say("""{"event":"outside","state":"on","addr":"100.64.0.7:28471","account":"me@example.com","expires":1800000000,"left":0,"all":0}""")
        assertEquals(Outside("on", null, "100.64.0.7:28471", "me@example.com", 1800000000), ways.poll(3, TimeUnit.SECONDS))
        assertTrue(link.running)
    }

    @Test(timeout = 10000) fun anEndNobodyAskedForIsTold() {
        begin()
        child.news.close()
        assertEquals(Link.View("failed"), view())
        assertTrue(ended.await(3, TimeUnit.SECONDS))
        assertFalse(link.running)
        link.wifi("192.168.0.5/24") // nobody is listening, and that is no crash
    }

    @Test(timeout = 10000) fun whatItDoesNotKnowEndsIt() {
        begin()
        child.say("""{"event":"wifi","addr":"192.168.0.5:1"}""")
        assertEquals("open", view()!!.state)
        child.say("panic: something")
        assertEquals("failed", view()!!.state)
        assertTrue(ended.await(3, TimeUnit.SECONDS))
        assertFalse(child.alive)
    }
}
