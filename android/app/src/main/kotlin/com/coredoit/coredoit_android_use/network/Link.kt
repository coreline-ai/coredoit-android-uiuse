package com.coredoit.coredoit_android_use.network

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** What a computer hears when it connects. Only [READY] carries a session and its grant. */
internal class Welcome(val state: String, val session: String = "", val grant: String = "") {
    /** Where this device can be reached from another network, "off", "login" while its owner has to do that, or "". */
    var outside = ""

    companion object {
        const val READY = "ready"
        const val NO_SESSION = "no_session"
        const val HELD = "held"
    }
}

/**
 * How this device can be reached from another network: off, starting, login (at [url]), approval, on or failed.
 * [account] is whose Tailscale network it is in, and [expires] when that login ends, in seconds since 1970.
 */
internal data class Outside(val state: String, val url: String? = null, val address: String? = null,
                            val account: String? = null, val expires: Long = 0)

/** Decides for the link process. Called one at a time, and never on the main thread. */
internal interface LinkOwner {
    fun welcome(key: String) = Welcome(Welcome.NO_SESSION)
    /** The numbers matched. [error] is "" when the computer was let in, "full" or anything else. */
    fun paired(key: String, name: String) = Paired("refused")
    /** An attempt failed. */
    fun tried(left: Int, all: Int) = Unit
    fun changed(view: Link.View) = Unit
    /** A saved computer asks how the way outside stands, or to open it or log in again for the owner. */
    fun ask(key: String, on: Boolean, renew: Boolean) = Outside("off")
    fun outside(view: Outside) = Unit
    class Paired(val error: String, val once: Boolean = false)
}

/**
 * The child process that the owner's computers talk to: a pairing or a session, never both. Orders go to its standard
 * input, so it ends with this app. Nothing it says is logged: a number or a grant could be in there.
 */
internal class Link(private val process: Process, private val owner: LinkOwner, private val ended: () -> Unit) {
    /** [state] is starting, no_wifi, open or failed. [address] is where this device listens. */
    data class View(val state: String, val address: String? = null)

    enum class Mode { PAIR, SESSION }

    @Volatile var view = View("starting")
        private set
    @Volatile private var closed = false
    val running get() = !closed && process.isAlive

    fun start(mode: Mode, proof: String, seed: String, app: String, name: String) {
        send("start", "mode" to mode.name.lowercase(), "proof" to proof, "seed" to seed, "app" to app, "name" to name)
        thread(name = "coredoit-link", isDaemon = true) {
            try {
                process.inputStream.bufferedReader().use { lines ->
                    while (true) if (!receive(lines.readLine() ?: break)) break
                }
            } catch (_: IOException) {
                // Closing the pipe is part of the normal end.
            } finally {
                val unexpected = !closed
                close()
                if (unexpected) {
                    show(View("failed"))
                    ended()
                }
            }
        }
    }

    /** This device's address in the Wi-Fi, or null without one. */
    fun wifi(address: String?) = send("wifi", "addr" to address.orEmpty())

    /** The computers that may connect. Any other one is cut off. */
    fun computers(keys: List<String>) = send("computers", "keys" to keys)

    /** Another login, before the one of now ends. */
    fun renew() = send("renew")

    fun pin(number: String?) = send("pin", "pin" to number.orEmpty())

    fun close() {
        if (closed) return
        closed = true
        runCatching { process.outputStream.close() }
        process.destroy()
    }

    /** Until then nobody else may use what the process works with. */
    fun awaitEnd() {
        if (runCatching { process.waitFor(900, TimeUnit.MILLISECONDS) }.getOrDefault(false)) return
        process.destroyForcibly()
        runCatching { process.waitFor(1, TimeUnit.SECONDS) }
    }

    private fun show(next: View) {
        if (view == next) return
        view = next
        owner.changed(next)
    }

    private fun send(op: String, vararg fields: Pair<String, Any>) {
        val line = JsonObject(mapOf("op" to JsonPrimitive(op)) + fields.associate { (name, value) ->
            name to when (value) {
                is Boolean -> JsonPrimitive(value)
                is Number -> JsonPrimitive(value)
                is List<*> -> JsonArray(value.map { JsonPrimitive(it as String) })
                else -> JsonPrimitive(value as String)
            }
        }).toString() + "\n"
        try {
            synchronized(process) {
                process.outputStream.write(line.toByteArray())
                process.outputStream.flush()
            }
        } catch (_: IOException) {
            // It ended. The reading side says so.
        }
    }

    private fun receive(line: String): Boolean {
        val event = runCatching { Json.parseToJsonElement(line) as JsonObject }.getOrNull() ?: return false
        fun text(name: String) = event[name]?.jsonPrimitive?.contentOrNull.orEmpty()
        fun number(name: String) = event[name]?.jsonPrimitive?.intOrNull ?: 0
        fun flag(name: String) = event[name]?.jsonPrimitive?.booleanOrNull == true
        val id = event["id"]?.jsonPrimitive?.longOrNull ?: 0
        if (closed) return false
        when (text("event")) {
            "ready" -> Unit
            "wifi" -> show(when {
                text("addr").isNotEmpty() -> View("open", text("addr"))
                text("code").isNotEmpty() -> View("failed")
                else -> View("no_wifi")
            })
            "tried" -> owner.tried(number("left"), number("all"))
            "paired" -> {
                val result = runCatching { owner.paired(text("key"), text("name")) }.getOrElse { LinkOwner.Paired("failed") }
                send("saved", "id" to id, "error" to result.error, "once" to result.once)
            }
            "hello" -> {
                val welcome = runCatching { owner.welcome(text("key")) }.getOrElse { Welcome(Welcome.NO_SESSION) }
                send("welcome", "id" to id, "state" to welcome.state, "session" to welcome.session, "grant" to welcome.grant,
                    "outside" to welcome.outside)
            }
            "ask" -> {
                val answer = runCatching { owner.ask(text("key"), flag("on"), flag("renew")) }.getOrElse { Outside("failed") }
                send("outside", "id" to id, "state" to answer.state, "url" to answer.url.orEmpty(), "addr" to answer.address.orEmpty(),
                    "account" to answer.account.orEmpty(), "expires" to answer.expires)
            }
            "outside" -> owner.outside(Outside(text("state"), text("url").takeIf(TailnetUrl::login), text("addr").ifEmpty { null },
                text("account").ifEmpty { null }, event["expires"]?.jsonPrimitive?.longOrNull ?: 0))
            else -> return false
        }
        return true
    }
}
