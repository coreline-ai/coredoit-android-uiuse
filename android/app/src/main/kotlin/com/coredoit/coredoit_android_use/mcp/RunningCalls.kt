package com.coredoit.coredoit_android_use.mcp

import com.coredoit.coredoit_android_use.engine.contract.Refused
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The tool calls being worked on, so that a client can stop one it no longer waits for. The MCP library neither
 * acts on `notifications/cancelled` nor tells a tool the id of its request, so both are read from the HTTP request.
 * Stopping undoes nothing: what already reached the app stays done.
 */
internal class RunningCalls {
    /** One HTTP request, carried to the tool in its coroutine context. */
    class Call : AbstractCoroutineContextElement(Call) {
        companion object Key : CoroutineContext.Key<Call>
        internal var id: Pair<String?, JsonElement>? = null
        private var worker: Thread? = null
        private var stopped = false

        fun <T> run(block: () -> T): T {
            synchronized(this) {
                if (stopped) throw Refused("cancelled")
                worker = Thread.currentThread()
            }
            try {
                return block()
            } finally {
                synchronized(this) {
                    worker = null
                    // Meant for this call, never for the next one on the same thread.
                    if (stopped) Thread.interrupted()
                }
            }
        }

        /** Whether the call is still running. */
        internal fun stop(): Boolean = synchronized(this) {
            stopped = true
            worker?.interrupt()
            worker != null
        }
    }

    private val open = ConcurrentHashMap<Pair<String?, JsonElement>, Call>()

    /** [body] is one POST of [session]. A call is only ever stopped from the MCP session that made it. */
    suspend fun receive(session: String?, body: ByteArray, call: Call) {
        val message = runCatching { Json.parseToJsonElement(body.decodeToString()) as JsonObject }.getOrNull() ?: return
        when ((message["method"] as? JsonPrimitive)?.content) {
            "tools/call" -> message["id"]?.let {
                call.id = session to it
                open[session to it] = call
            }
            "notifications/cancelled" -> {
                val id = (message["params"] as? JsonObject)?.get("requestId") ?: return
                val running = open[session to id] ?: return
                // Some waits inside Android swallow an interrupt, so it is repeated until the call has ended.
                repeat(40) {
                    if (!running.stop()) return
                    delay(50)
                }
            }
        }
    }

    fun done(call: Call) { call.id?.let { open.remove(it, call) } }
}
