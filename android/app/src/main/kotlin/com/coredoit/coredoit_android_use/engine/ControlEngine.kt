package com.coredoit.coredoit_android_use.engine

import com.coredoit.coredoit_android_use.engine.contract.*
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** One instance per user grant. All calls run off the UI thread. */
class ControlEngine(
    private val port: ScreenPort,
    private val canRead: () -> Boolean,
    private val canControl: () -> Boolean,
    private val target: String,
    private val appLabel: String = target,
    private val commands: AppCommands? = null,
    private val consent: ActionConsent? = null,
    val taskRemaining: (() -> Long)? = null,
    val repeatRead: () -> Boolean = { false },
    val standbyRemaining: (() -> Long)? = null,
    private val scrollOnly: Boolean = false,
    private val browse: Boolean = false,
    private val approvedLaunch: ((() -> Boolean) -> Outcome)? = null,
) {
    private val busy = AtomicBoolean()
    private class Reference(val id: String, val digest: ByteArray, val ids: Set<String>)
    private var latest: Reference? = null

    data class Status(val packageName: String, val label: String, val canControl: Boolean)

    fun status(): Status {
        checkRead()
        return Status(target, appLabel, canControl())
    }

    internal fun actionLease(): () -> Boolean {
        if (!canBrowse()) throw Refused("read_only")
        return consent?.scrollLease() ?: throw Refused("busy")
    }

    internal fun select(frame: Screen, node: String, raw: String, start: Int, end: Int,
                        copy: Boolean, valid: () -> Boolean) = exclusive {
        latest = null
        val fresh = read()
        if (fresh.truncated || fresh.copy(revision = frame.revision) != frame || !valid())
            throw Refused("stale_snapshot")
        port.select(fresh,node,raw,start,end,copy) { canRead() && valid() }
    }

    fun canBrowse() = (scrollOnly && canRead()) || (browse && consent?.browseGranted() == true)
    fun canRequestActions() = consent?.enabled() == true
    fun lastInput() = consent?.lastInput()
    fun approvalRemaining() = consent?.remainingMs()
    fun actionStatus() = consent?.status()

    private fun checkRead() {
        if (!canRead() || Thread.currentThread().isInterrupted) throw Refused("cancelled")
    }

    private fun read(): Screen {
        checkRead()
        val frame = try {
            port.read()
        } catch (e: Refused) {
            throw e
        } catch (_: Exception) {
            throw Refused("read_failed")
        }
        checkRead()
        if (frame.packageName != target) throw Refused("blocked_app")
        return frame
    }

    // Keep a fingerprint and opaque paths, never the raw screen between calls.
    private fun fingerprint(frame: Screen): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        fun field(value: String) {
            val bytes = value.toByteArray()
            hash.update(bytes.size.toString().toByteArray())
            hash.update(':'.code.toByte())
            hash.update(bytes)
        }
        field(frame.packageName)
        field(frame.windowId.toString())
        field(frame.revision.toString())
        field(frame.truncated.toString())
        for (node in frame.nodes) {
            field(node.id)
            field(node.text)
            field(node.description)
            field(node.bounds)
            field(node.resource)
            field(node.clipped.toString())
            field(node.obscured.toString())
            field(node.actions.size.toString())
            node.actions.forEach(::field)
        }
        return hash.digest()
    }

    private fun publish(frame: Screen, visible: List<Node> = frame.nodes): Snapshot {
        val id = UUID.randomUUID().toString()
        latest = Reference(id, fingerprint(frame), visible.map { it.id }.toSet())
        return Snapshot(id, frame.copy(nodes = visible))
    }

    private fun consume(id: String, nodeId: String? = null): Screen {
        val ref = latest?.takeIf { it.id == id } ?: throw Refused("stale_snapshot")
        latest = null
        if (nodeId != null && nodeId !in ref.ids) throw Refused("invalid_node")
        val frame = read()
        if (!ref.digest.contentEquals(fingerprint(frame))) throw Refused("stale_snapshot")
        return frame
    }

    fun find(text: String): Snapshot = exclusive {
        if (text.isBlank()) throw Refused("invalid_arguments")
        val frame = read()
        publish(frame, frame.nodes.filter { it.text == text || it.description == text })
    }

    private inline fun <T> exclusive(block: () -> T): T {
        if (!busy.compareAndSet(false, true)) throw Refused("busy")
        return try {
            block()
        } finally {
            busy.set(false)
        }
    }

    internal fun verify(id: String, nodeId: String): Screen = exclusive {
        val ref = latest?.takeIf { it.id == id && nodeId in it.ids } ?: throw Refused("stale_snapshot")
        val frame = read()
        if (!ref.digest.contentEquals(fingerprint(frame))) throw Refused("stale_snapshot")
        frame
    }

    internal fun original(id: String, node: String): String {
        val expected = verify(id, node)
        val value = port.original(expected, node)
        checkRead()
        return value
    }

    internal fun stableDigest(screen: Screen) = fingerprint(screen.copy(revision = 0)).toList()
    internal fun assertCurrent(expected: Screen) = exclusive {
        if (read() != expected) throw Refused("stale_snapshot")
    }

    fun consumeForCapture(id: String): Snapshot = exclusive { Snapshot(id, consume(id)) }

    // Full-screen reads only. Revision churn is not a UI change, and a
    // truncated tree cannot establish equality. Never retain previous UI data.
    private var baseline: Pair<String, ByteArray>? = null
    fun screen(): Snapshot = exclusive {
        val frame = read()
        val snapshot = publish(frame)
        val prior = baseline
        val digest = if (frame.truncated) null else fingerprint(frame.copy(revision = 0))
        baseline = digest?.let { snapshot.snapshotId to it }
        if (prior == null || digest == null) snapshot
        else snapshot.copy(previousScreenId = prior.first, treeChanged = !prior.second.contentEquals(digest))
    }

    fun waitFor(text: String, timeoutMs: Long = 3000L): Snapshot {
        if (text.isBlank() || timeoutMs !in 1L..10_000L) throw Refused("invalid_arguments")
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            checkRead()
            if (deadline - System.nanoTime() <= 0) throw Refused("timeout")
            val frame = exclusive {
                val current = read()
                // Same rule as find: many apps label controls only through descriptions.
                if (current.nodes.any { it.text == text || it.description == text }) return publish(current)
                current
            }
            val left = deadline - System.nanoTime()
            if (left <= 0) throw Refused("timeout")
            try {
                port.awaitChange(frame.revision, ((left + 999_999L) / 1_000_000L).coerceAtMost(100L))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw Refused("cancelled")
            }
        }
    }

    private fun appAction(action: AppCommands.() -> Outcome): Outcome = try {
        exclusive {
            checkRead()
            if (!canControl()) throw Refused("read_only")
            val platform = commands ?: throw Refused("unsupported_action")
            platform.action()
        }
    } catch (e: Refused) {
        Outcome("not_sent", e.code)
    } catch (_: Exception) {
        Outcome("unknown", "delivery_failed")
    }

    fun openApp(packageName: String): Outcome {
        if (approvedLaunch != null && consent?.enabled() == true && !canControl()) {
            return try {
                exclusive {
                    checkRead()
                    if (packageName != target) throw Refused("blocked_app")
                    latest = null
                    consent.proposeLaunch(target)
                    Outcome("pending_approval")
                }
            } catch (e: Refused) { Outcome("not_sent", e.code) }
        }
        return appAction {
            if (packageName != target) throw Refused("blocked_app")
            latest = null
            open()
        }
    }

    fun navigate(snapshotId: String, home: Boolean): Outcome = appAction {
        consume(snapshotId)
        checkRead()
        if (!canControl()) throw Refused("cancelled")
        if (home) this.home() else back()
    }

    // A readback may confirm visible text, never that the app committed it.
    // A failed observation must not turn a dispatched edit into a retryable failure.
    private fun perform(frame: Screen, command: Command, allowed: () -> Boolean): Outcome {
        val outcome = port.perform(frame, command, allowed)
        if (command.action != "type" || outcome.outcome != "sent") return outcome
        val observation = try {
            val before = frame.nodes.single { it.id == command.nodeId }
            var after = if (allowed() && command.value.length < 256) read() else null
            // Some editors update the node after ACTION_SET_TEXT returns. Never write twice.
            for (delay in listOf(60L, 90L, 100L)) {
                val current = after ?: break
                val same = current.nodes.singleOrNull { it.id == before.id && it.resource == before.resource &&
                    "type" in it.actions } ?: break
                if (current.windowId != frame.windowId || current.truncated || !allowed() ||
                    same.text == command.value) break
                port.awaitChange(current.revision, delay)
                after = if (allowed()) read() else null
            }
            val field = after?.nodes?.singleOrNull { it.id == before.id && it.resource == before.resource &&
                "type" in it.actions }
            when {
                after == null || after.windowId != frame.windowId || after.truncated ||
                    field == null || !allowed() -> "unavailable"
                field.text == command.value -> "matched"
                else -> "different"
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            "unavailable"
        } catch (_: Exception) { "unavailable" }
        return outcome.copy(display = observation)
    }

    internal fun awaitRevision(revision: Long, ms: Long) {
        checkRead()
        port.awaitChange(revision, ms)
        checkRead()
    }

    fun execute(command: Command): Outcome = executeWhile(command) { true }

    internal fun executeWhile(command: Command, active: () -> Boolean): Outcome = try {
        exclusive {
            checkRead()
            val proposal = !canControl()
            if (proposal && !(scrollOnly && command.action == "scroll") && (consent?.enabled() != true || command.action !in setOf("click", "type", "scroll")))
                throw Refused("read_only")
            val expected = consume(command.snapshotId, command.nodeId)
            val node = expected.nodes.singleOrNull { it.id == command.nodeId }
                ?: throw Refused("invalid_node")
            val valid = when (command.action) {
                "click", "long_click" -> command.value.isEmpty()
                "swipe" -> command.value in SWIPE_DIRECTIONS
                "type" -> true
                "scroll" -> command.value == "forward" || command.value == "backward"
                else -> false
            }
            if (!valid || command.action !in node.actions) throw Refused("invalid_action")
            if (proposal) {
                if (expected.truncated) throw Refused("unsafe_preview")
                if ((scrollOnly || browse) && command.action == "scroll") {
                    val lease = if (scrollOnly) canRead else consent?.scrollLease() ?: throw Refused("busy")
                    return@exclusive try {
                        perform(expected, command) { active() && canRead() && lease() && !Thread.currentThread().isInterrupted }
                    } catch (error: Refused) { throw error }
                      catch (_: Exception) { Outcome("unknown", "delivery_failed") }
                }
                checkNotNull(consent).propose(command, node, target, fingerprint(expected.copy(revision = 0)))
                return@exclusive Outcome("pending_approval")
            }
            val allowed = { active() && canRead() && canControl() && !Thread.currentThread().isInterrupted }
            if (!allowed()) throw Refused("cancelled")
            try {
                perform(expected, command, allowed)
            } catch (e: Refused) {
                throw e
            } catch (_: Exception) {
                Outcome("unknown", "delivery_failed")
            }
        }
    } catch (e: Refused) {
        Outcome("not_sent", e.code)
    }

    // Switching to approval changes the revision. Compare the full tree and window,
    // then let the platform check the current revision immediately before dispatch.
    fun deliver(item: ActionConsent.Request): Outcome {
        val gate = consent ?: return Outcome("not_sent", "read_only")
        if (!gate.claim(item)) return Outcome("not_sent", "cancelled")
        val outcome = deliverClaimed(gate, item)
        gate.finish(item, outcome)
        return outcome
    }

    private fun deliverClaimed(gate: ActionConsent, item: ActionConsent.Request): Outcome {
        val allowed = { gate.valid(item) && canRead() && !Thread.currentThread().isInterrupted }
        return try {
            while (allowed()) {
                val result = exclusive {
                    if (item.command.action == "open_app") {
                        if (item.command.value != target || !allowed()) throw Refused("cancelled")
                        latest = null
                        return@exclusive approvedLaunch?.invoke(allowed) ?: throw Refused("read_only")
                    }
                    val now = try { read() } catch (_: Refused) { return@exclusive null }
                    if (!item.fingerprint.contentEquals(fingerprint(now.copy(revision = 0))))
                        throw Refused("stale_snapshot")
                    if (!allowed()) throw Refused("cancelled")
                    latest = null
                    perform(now, item.command, allowed)
                }
                if (result != null) return result
                Thread.sleep(150)
            }
            Outcome("not_sent", "cancelled")
        } catch (e: Refused) {
            Outcome("not_sent", e.code)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            Outcome("not_sent", "cancelled")
        } catch (_: Exception) {
            Outcome("unknown", "delivery_failed")
        }
    }
}
