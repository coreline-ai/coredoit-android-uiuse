package com.coredoit.coredoit_android_use.capture

import com.coredoit.coredoit_android_use.engine.contract.Refused
import kotlin.concurrent.thread

/** One in-memory slot. Re-polling the same snapshot never repeats the capture or prompt. */
internal class PreviewDelivery(private val now: () -> Long) {
    private class Ticket(val id: String, val owner: Any, var until: Long) {
        var payload: ByteArray? = null
        var failure: String? = null
    }
    private var slot: Ticket? = null

    @Synchronized fun clear() {
        slot?.payload?.fill(0)
        slot = null
    }

    @Synchronized private fun current(t: Ticket): Boolean = slot === t && now() < t.until

    @Synchronized fun request(id: String, owner: Any, capture: (() -> Boolean) -> ByteArray): ByteArray? {
        val previous = slot
        if (previous != null) {
            if (!current(previous) || previous.owner != owner) {
                clear()
                if (previous.id == id) throw Refused("cancelled")
            } else {
                if (previous.id != id) throw Refused("image_busy")
                previous.failure?.let { clear(); throw Refused(it) }
                val data = previous.payload ?: return null
                slot = null
                return data
            }
        }
        val ticket = Ticket(id, owner, now() + 65_000)
        slot = ticket
        thread(isDaemon = true, name = "screen-preview") {
            try {
                val data = capture { current(ticket) }
                synchronized(this) {
                    if (current(ticket)) {
                        ticket.payload = data
                        ticket.until = now() + 15_000
                    } else data.fill(0)
                }
            } catch (e: Exception) {
                synchronized(this) {
                    ticket.failure = (e as? Refused)?.code ?: "capture_failed"
                    ticket.until = now() + 15_000
                }
            }
            // Bound memory even when the caller disconnects without collecting.
            while (current(ticket)) Thread.sleep(250)
            synchronized(this) { if (slot === ticket) clear() }
        }
        return null
    }
}
