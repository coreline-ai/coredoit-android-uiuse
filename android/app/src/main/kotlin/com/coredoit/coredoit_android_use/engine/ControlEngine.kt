package com.coredoit.coredoit_android_use.engine

import com.coredoit.coredoit_android_use.engine.contract.*
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

private val TRANSIENT = setOf("obscured_window", "ambiguous_window", "no_screen", "not_ready", "blocked_app", "wrong_target", "stale_snapshot")
private val INVISIBLE = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]")
// A tree walk that overlaps an accessibility event (a list still settling) is torn.
private const val TORN_READS = 4
private const val TORN_PAUSE_MS = 40L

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

    /** True while this session may act immediately (full control) and still read the app. */
    internal fun fullControl(): Boolean = canControl() && canRead()

    internal fun actionLease(): () -> Boolean {
        // Full control already lets this session act without prompts; the lease ends with it.
        if (canControl()) return { canControl() && canRead() }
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

    // A torn walk is not a different screen. Reading again sends nothing and skips no check:
    // a stored reference still has to match the new revision. Bounded, so callers that need
    // a quiet screen still see stale_snapshot while it keeps changing.
    private fun read(): Screen {
        var torn = 0
        while (true) {
            checkRead()
            val frame = try {
                port.read()
            } catch (e: Refused) {
                if (e.code != "stale_snapshot" || ++torn >= TORN_READS) throw e
                try {
                    Thread.sleep(TORN_PAUSE_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw Refused("cancelled")
                }
                continue
            } catch (_: Exception) {
                throw Refused("read_failed")
            }
            checkRead()
            if (frame.packageName != target) throw Refused("blocked_app")
            return frame
        }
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

    /**
     * After an app launch or switch, wait briefly until the target screen is readable.
     * Read-only: never sends or repeats a command, never throws. Transition windows and the
     * previous app can still be on screen for a moment after the platform reports success.
     */
    internal fun settle(timeoutMs: Long = 2000L): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            try {
                read()
                return true
            } catch (e: Refused) {
                if (e.code !in TRANSIENT) return false
            } catch (_: Exception) {
                return false
            }
            if (deadline - System.nanoTime() <= 0) return false
            try {
                Thread.sleep(100)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    // An approval must name what the user sees. A clickable container often keeps its words
    // in child nodes; borrow only that node's own visible descendants, never siblings.
    private fun labeled(frame: Screen, node: Node): Node {
        if (node.text.isNotBlank() || node.description.isNotBlank()) return node
        val words = frame.nodes.asSequence()
            .filter { it.id.startsWith(node.id + ".") && !it.obscured }
            .map { it.text.ifBlank { it.description }.replace(INVISIBLE, "").trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(" ")
        return if (words.isEmpty()) node else node.copy(description = words.take(100))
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
            open().also { if (it.outcome == "sent") settle() }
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

    fun execute(command: Command): Outcome = executeWhile(command, { true })

    /** What a sent action left on screen: a published snapshot and the text that changed. */
    internal data class Settled(val snapshot: Snapshot, val treeChanged: Boolean, val windowChanged: Boolean,
                                val changedText: List<String>, val moreChanges: Boolean)

    /**
     * Observation only, after an action was sent: wait until two reads agree (at most [maxMs]),
     * publish that screen and compare it with [prior], the screen the action was checked on.
     * Never resends and never turns a sent action into a failure: any problem returns null.
     */
    internal fun observeAfter(prior: Screen, maxMs: Long = 800L): Settled? = try {
        val end = System.nanoTime() + maxMs * 1_000_000L
        var last = screen()
        while (System.nanoTime() < end) {
            awaitRevision(last.screen.revision, minOf(150L, (end - System.nanoTime()) / 1_000_000L).coerceAtLeast(1L))
            val next = screen()
            val same = next.screen.windowId == last.screen.windowId && next.screen.nodes == last.screen.nodes
            last = next
            if (same) break
        }
        val now = last.screen
        val windowChanged = now.windowId != prior.windowId
        val before = prior.nodes.associateBy { it.id }
        val changed = if (now.truncated) emptyList() else now.nodes.filter { node ->
            node.text.isNotBlank() && !node.obscured && !node.clipped &&
                (windowChanged || before[node.id]?.text != node.text)
        }.map { it.text }
        Settled(last, stableDigest(now) != stableDigest(prior), windowChanged, changed.take(16), changed.size > 16)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    } catch (_: Exception) { null }

    /** [before] receives the screen the command was checked against, for this call only. */
    internal fun executeWhile(command: Command, active: () -> Boolean, before: ((Screen) -> Unit)? = null): Outcome = try {
        exclusive {
            checkRead()
            val proposal = !canControl()
            if (proposal && !(scrollOnly && command.action == "scroll") && (consent?.enabled() != true || command.action !in setOf("click", "type", "scroll")))
                throw Refused("read_only")
            val expected = consume(command.snapshotId, command.nodeId)
            before?.invoke(expected)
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
                checkNotNull(consent).propose(command, labeled(expected, node), target, fingerprint(expected.copy(revision = 0)))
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
                        val launched = approvedLaunch?.invoke(allowed) ?: throw Refused("read_only")
                        if (launched.outcome == "sent") settle()
                        return@exclusive launched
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
