package com.coredoit.coredoit_android_use.engine

import com.coredoit.coredoit_android_use.engine.contract.*
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

private val TRANSIENT = setOf("obscured_window", "ambiguous_window", "no_screen", "not_ready", "blocked_app", "wrong_target", "stale_snapshot")
private val INVISIBLE = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]")
/** Refusals of the request itself, decided before anything reaches the app. */
private val UNSENT = setOf("invalid_node", "invalid_action", "unsupported_action", "screen_truncated")
/** Refused as a whole or handed over as a whole, with no step in between: safe to ask for again after a refusal. */
private val PLAIN_ACTIONS = setOf("click", "long_click", "scroll")
private const val DISPATCH_TRIES = 3
/** This many buttons under other names are another page or other list items. */
private const val RENAMED = 3
/** A row of clicks: how many, how long, and how often one may be refused unsent because the screen just moved. */
internal const val SEQUENCE_MAX = 20
private const val SEQUENCE_MS = 15_000L
private const val SEQUENCE_LOOKS = 3
// Seen while a page or keyboard slides in after an action. The app itself is still in front.
private val MOVING = setOf("obscured_window", "ambiguous_window", "no_screen", "stale_snapshot")
// A tree walk that overlaps an accessibility event (a list still settling) is torn.
private const val TORN_READS = 4
private const val TORN_PAUSE_MS = 40L
// After a launch or navigation: how long to look, and what counts as a screen that is there to stay.
private const val LAUNCH_MS = 4000L
/** After an action that seems to have changed nothing: how long the app has to react. */
private const val QUIET_MS = 400L
private const val BACK_MS = 1500L
private const val HOME_MS = 1000L
private const val STEADY_MS = 250L
private const val MOVING_MS = 800L
private const val UNCHANGED_MS = 700L
private const val LEFT_MS = 500L
private const val LOOK_MS = 50L
// Screens handed out that a refusal can still be compared with. Only the latest one can be acted on.
private const val KNOWN_SCREENS = 4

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
    /** The owner holds the session: nothing is read or sent until they go on. Its permissions stay as they are. */
    private val held: () -> Boolean = { false },
) {
    private val busy = AtomicBoolean()
    private class Print(val text: Long, val resource: Long, val checked: String?, val whole: Long,
                        /** What this control is called, null for a node nothing can be done with. */ val control: Long?)
    /** Fingerprints of a screen: enough to tell what changed on it, never what it said. */
    private class Traces(val window: Int, val stable: List<Byte>, val prints: Map<String, Print>)
    private class Reference(val id: String, val digest: ByteArray, val same: ByteArray, val ids: Set<String>)
    private var latest: Reference? = null
    private val known = object : LinkedHashMap<String, Traces>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Traces>) = size > KNOWN_SCREENS
    }

    data class Status(val packageName: String, val label: String, val canControl: Boolean)

    /** Also answers while the owner holds the session, so a caller can tell that from an ended one. */
    fun status(): Status {
        checkGrant()
        return Status(target, appLabel, canControl())
    }

    internal fun paused(): Boolean = held()

    /** False when another app is in front and [openApp] comes first. */
    internal fun inFront(): Boolean? = if (held()) null else runCatching { port.inFront() }.getOrNull()

    /** True while this session may act immediately (full control) and still read the app. */
    internal fun fullControl(): Boolean = canControl() && canRead()

    internal fun actionLease(): () -> Boolean {
        // Full control already lets this session act without prompts; the lease ends with it.
        if (canControl()) return { canControl() && canRead() && !held() }
        if (!canBrowse()) throw Refused("read_only")
        val lease = consent?.scrollLease() ?: throw Refused("busy")
        return { lease() && !held() }
    }

    internal fun select(frame: Screen, node: String, raw: String, start: Int, end: Int,
                        copy: Boolean, valid: () -> Boolean) = exclusive {
        latest = null
        val fresh = read()
        if (fresh.truncated || fresh.copy(revision = frame.revision) != frame || !valid())
            throw Refused("stale_snapshot")
        port.select(fresh,node,raw,start,end,copy) { canRead() && valid() && !held() }
    }

    fun canBrowse() = (scrollOnly && canRead()) || (browse && consent?.browseGranted() == true)
    fun canRequestActions() = consent?.enabled() == true
    fun lastInput() = consent?.lastInput()
    fun approvalRemaining() = consent?.remainingMs()
    fun actionStatus() = consent?.status()

    private fun checkGrant() {
        if (!canRead() || Thread.currentThread().isInterrupted) throw Refused("cancelled")
    }

    private fun checkRead() {
        checkGrant()
        if (held()) throw Refused("paused")
    }

    // A torn walk is not a different screen. Reading again sends nothing and skips no check:
    // a stored reference still has to match what was read. Bounded, so callers that need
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
    // The keyboard is left out: it changes no node, and what it covers already loses its actions.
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
            field(node.checked.orEmpty())
            field(node.actions.size.toString())
            node.actions.forEach(::field)
        }
        return hash.digest()
    }

    // What an action needs to be the same. Android also announces events that change nothing on the screen, so the
    // event counter is left out while the whole window compares equal. A truncated tree cannot show that:
    // there the counter has to match too. The platform still checks tree and counter right before it sends.
    private fun identity(frame: Screen) = fingerprint(if (frame.truncated) frame else frame.copy(revision = 0))

    private fun print(node: Node): Print {
        // FNV-1a: only ever compared with another print of this session, in memory.
        fun mark(vararg fields: String): Long {
            var hash = -0x340d631b7bdddcdbL
            for (field in fields) {
                for (char in field) hash = (hash xor char.code.toLong()) * 0x100000001b3L
                hash = (hash xor 0x10000L) * 0x100000001b3L
            }
            return hash
        }
        return Print(mark(node.text), mark(node.resource), node.checked, mark(node.text, node.description, node.resource,
            node.bounds, node.actions.joinToString(","), node.checked.orEmpty(), "${node.clipped}${node.obscured}"),
            if (node.actions.isEmpty()) null else mark(node.text, node.description, node.resource))
    }

    private fun traces(frame: Screen) = Traces(frame.windowId, stableDigest(frame), frame.nodes.associate { it.id to print(it) })

    private fun publish(frame: Screen, visible: List<Node> = frame.nodes, more: Collection<Node> = emptyList(),
                        id: String = shortId()): Snapshot {
        latest = Reference(id, fingerprint(frame), identity(frame), (visible + more).map { it.id }.toSet())
        synchronized(known) { known[id] = traces(frame) }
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

    // Actions accept a screen that is the same in everything it shows. An image or original text may hold
    // what the tree does not, so there any event since the reference still counts ([exact]).
    private fun consume(id: String, nodeId: String? = null, exact: Boolean = false, also: List<String> = emptyList()): Screen {
        val ref = latest?.takeIf { it.id == id } ?: throw Refused("stale_snapshot")
        latest = null
        if (nodeId != null && nodeId !in ref.ids || !ref.ids.containsAll(also)) throw Refused("invalid_node")
        val frame = read()
        val same = if (exact) ref.digest.contentEquals(fingerprint(frame)) else ref.same.contentEquals(identity(frame))
        if (!same) throw Refused("stale_snapshot")
        return frame
    }

    fun find(text: String): Snapshot = exclusive {
        if (text.isBlank()) throw Refused("invalid_arguments")
        val frame = read()
        val hits = frame.nodes.filter { it.text == text || it.description == text }
        val controls = controls(frame, hits)
        val lists = if (hits.isEmpty()) frame.nodes.filter { "scroll" in it.actions && !it.obscured } else emptyList()
        publish(frame, hits, controls.values + lists).copy(controls = controls, lists = lists)
    }

    // Apps often put the words in a child of the item that takes the click. Only a real
    // ancestor counts, never a sibling, and the closest one wins.
    private fun controls(frame: Screen, hits: List<Node>): Map<String, Node> {
        val byId = frame.nodes.associateBy { it.id }
        return hits.filter { "click" !in it.actions && "type" !in it.actions }.mapNotNull { hit ->
            generateSequence(hit.id) { id -> id.substringBeforeLast('.', "").ifEmpty { null } }.drop(1)
                .mapNotNull { byId[it] }.firstOrNull { "click" in it.actions && !it.obscured }
                ?.let { hit.id to it }
        }.toMap()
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

    fun consumeForCapture(id: String): Snapshot = exclusive { Snapshot(id, consume(id, exact = true)) }

    // Full-screen reads only. Revision churn is not a UI change, and a
    // truncated tree cannot establish equality. Never retain previous UI data.
    private var baseline: Pair<String, ByteArray>? = null
    fun screen(): Snapshot = exclusive { publishFull(read()) }

    private fun publishFull(frame: Screen, id: String = shortId()): Snapshot {
        val snapshot = publish(frame, id = id)
        val prior = baseline
        val digest = if (frame.truncated) null else fingerprint(frame.copy(revision = 0))
        baseline = digest?.let { snapshot.snapshotId to it }
        return if (prior == null || digest == null) snapshot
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

    /** [arrived] is called once, only after the launch was sent and the engine has looked for the app's screen. */
    internal fun openApp(packageName: String, arrived: ((Arrival) -> Unit)? = null): Outcome {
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
            open().also { if (it.outcome == "sent") arrive(LAUNCH_MS).let { seen -> arrived?.invoke(seen) } }
        }
    }

    internal fun navigate(snapshotId: String, home: Boolean, arrived: ((Arrival) -> Unit)? = null): Outcome = appAction {
        val prior = consume(snapshotId)
        checkRead()
        if (!canControl()) throw Refused("cancelled")
        val outcome = if (home) this.home() else back()
        spend(snapshotId, outcome)
        if (outcome.outcome == "sent") arrive(if (home) HOME_MS else BACK_MS, prior, home).let { arrived?.invoke(it) }
        outcome
    }

    /**
     * What a sent launch or navigation left in front. Ready: [snapshot] is a steady screen of the target app,
     * and [change] compares it with the screen before, if there was one. Otherwise [reason] is the last refusal.
     */
    internal data class Arrival(val snapshot: Snapshot? = null, val change: Settled? = null, val reason: String? = null)

    /** For a switch, which is sent elsewhere: the same look at the app that should now be in front. */
    internal fun observeArrival(maxMs: Long = LAUNCH_MS): Arrival = try {
        exclusive { arrive(maxMs) }
    } catch (e: Refused) { Arrival(reason = e.code) }

    /**
     * Observation only, after the command was sent: never resends, never throws, ends within about [maxMs].
     * One readable moment proves nothing, an app may close its screen again at once. The same window has to
     * hold without a refusal in between, with equal content or, for a clock or video, for longer.
     * [prior] is the screen a navigation started from; it can still be readable before the move begins.
     * [leaving] expects another app in front, so the first sight of one ends the wait.
     */
    private fun arrive(maxMs: Long, prior: Screen? = null, leaving: Boolean = false): Arrival {
        val start = System.nanoTime()
        fun now() = (System.nanoTime() - start) / 1_000_000L
        fun same(a: Screen, b: Screen) = a.windowId == b.windowId && a.nodes == b.nodes && a.keyboard == b.keyboard
        var reason = "stale_snapshot"
        var last: Screen? = null
        var windowSince = 0L
        var contentSince = 0L
        var awaySince: Long? = null
        try {
            while (true) {
                try {
                    val frame = read()
                    val at = now()
                    val before = last
                    if (before?.windowId != frame.windowId) windowSince = at
                    if (before == null || !same(before, frame)) contentSince = at
                    last = frame
                    awaySince = null
                    val earliest = when {
                        leaving -> maxMs
                        prior != null && same(prior, frame) -> UNCHANGED_MS
                        else -> 0L
                    }
                    if (at >= earliest && (at - contentSince >= STEADY_MS || at - windowSince >= MOVING_MS)) {
                        val snapshot = publishFull(frame)
                        return Arrival(snapshot, prior?.let { compare(traces(it), snapshot) })
                    }
                } catch (e: Refused) {
                    reason = e.code
                    if (e.code !in TRANSIENT) return Arrival(reason = reason)
                    // A torn read says nothing about which app is in front.
                    if (e.code != "stale_snapshot") {
                        last = null
                        if (e.code != "wrong_target" && e.code != "blocked_app") awaySince = null
                        else {
                            val since = awaySince ?: now().also { awaySince = it }
                            // A launch may still be on its way; after back, another app that stays means we left.
                            if (leaving || prior != null && now() - since >= LEFT_MS) return Arrival(reason = reason)
                        }
                    }
                }
                // A screen that came up just before the limit may still prove steady.
                if (now() >= maxMs + (if (last == null) 0L else STEADY_MS)) return Arrival(reason = reason)
                Thread.sleep(LOOK_MS)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return Arrival(reason = "cancelled")
        } catch (_: Exception) {
            return Arrival(reason = "read_failed")
        }
    }

    // An event can slip in between the read above and the platform's own check, which then refuses before
    // sending anything. While the screen is still exactly the same, ask it again, a few times at most.
    private fun dispatch(expected: Screen, command: Command, allowed: () -> Boolean): Outcome {
        var frame = expected
        repeat(DISPATCH_TRIES) {
            val outcome = perform(frame, command, allowed)
            if (outcome.outcome != "not_sent" || outcome.errorCode != "stale_snapshot" ||
                command.action !in PLAIN_ACTIONS) return outcome
            frame = read()
            if (frame.truncated || !identity(frame).contentEquals(identity(expected))) return outcome
        }
        return Outcome("not_sent", "stale_snapshot")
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

    /** What a sent action left on screen: a published snapshot, the text and the on/off states that changed. */
    internal data class Settled(val snapshot: Snapshot, val treeChanged: Boolean, val windowChanged: Boolean,
                                val changedText: List<String>, val moreChanges: Boolean,
                                val changedState: List<Node> = emptyList(), val nodeIdsMoved: Boolean = false,
                                /** The page itself is another one, or part of it: there are controls the caller has not seen. */
                                val newControls: Boolean = false)

    /**
     * Observation only, after an action was sent: wait until two reads agree (at most [maxMs]),
     * publish that screen and compare it with [prior], the screen the action was checked on.
     * While a page or keyboard is still sliding in it looks again for a little longer. An app may take a moment
     * to react, so "nothing changed" is only said after [QUIET_MS]: a caller told so too early may act twice.
     * Never resends and never turns a sent action into a failure: any problem returns null.
     * [since] is the screen the caller knows, when that is an earlier one than [prior].
     */
    internal fun observeAfter(prior: Screen, maxMs: Long = 800L, since: Screen = prior): Settled? {
        val before = traces(prior)
        val known = if (since === prior) before else traces(since)
        return observed(maxMs, { it.windowId == before.window && stableDigest(it) == before.stable }) { compare(known, it) }
    }

    /**
     * What a row of clicks came to: [clicked] of them were sent, the last answer was [outcome], and [stopped] says why the
     * rest was not sent, null when nothing is left. [settled] compares the screen now with the one the caller chose from.
     */
    internal data class Sequence(val clicked: Int, val outcome: Outcome, val stopped: String? = null, val settled: Settled? = null)

    /**
     * Clicks the caller chose from one screen, in its order. It does not look in between, so each further click needs what the
     * caller saw: the same window, that very button (words, place, state, actions) and no controls it does not know. Anything
     * else ends the row. Each click passes every check of a single one, and one that was or may have been sent is never repeated.
     */
    internal fun clickSequence(snapshotId: String, nodeIds: List<String>, maxMs: Long = SEQUENCE_MS): Sequence {
        if (nodeIds.size !in 1..SEQUENCE_MAX) throw Refused("invalid_arguments")
        // A person who approves single actions cannot see what a later one will meet.
        if (!canControl()) throw Refused("read_only")
        val start = System.nanoTime()
        val limit = minOf(maxMs, taskRemaining?.invoke() ?: Long.MAX_VALUE)
        lateinit var origin: Screen
        val first = executeWhile(Command("click", snapshotId, nodeIds.first()), { true }, nodeIds) { seen ->
            if (seen.truncated && nodeIds.size > 1) throw Refused("screen_truncated")
            val clickable = seen.nodes.filter { "click" in it.actions }.map { it.id }.toSet()
            if (!clickable.containsAll(nodeIds)) throw Refused("invalid_action")
            origin = seen
        }
        if (first.outcome != "sent") return Sequence(0, first, first.errorCode)
        val chosen = nodeIds.map { id -> origin.nodes.single { it.id == id } }
        var clicked = 1
        var refused = 0
        var last = first
        var settled = observeAfter(origin)
        while (clicked < chosen.size) {
            val seen = settled ?: return Sequence(clicked, last, unreadable())
            val now = seen.snapshot.screen
            val button = unchanged(origin, now, chosen[clicked])
            val stop = when {
                now.windowId != origin.windowId -> "window_changed"
                now.truncated -> "screen_truncated"
                unknownControls(origin, now) -> "new_controls"
                button == null -> "button_changed"
                System.nanoTime() - start >= limit * 1_000_000L -> "time_limit"
                else -> null
            }
            if (stop != null) return Sequence(clicked, last, stop, seen)
            var sentFrom = now
            val outcome = executeWhile(Command("click", seen.snapshot.snapshotId, checkNotNull(button).id), { true }) { sentFrom = it }
            when {
                outcome.outcome == "sent" -> { clicked++; refused = 0; last = outcome }
                // The screen moved on after the look. Nothing was sent: look and compare again, a few times at most.
                outcome.outcome == "not_sent" && outcome.errorCode == "stale_snapshot" && ++refused < SEQUENCE_LOOKS -> Unit
                outcome.outcome == "not_sent" -> return Sequence(clicked, last, outcome.errorCode, observeAfter(now, since = origin))
                else -> return Sequence(clicked, outcome, outcome.errorCode, observeAfter(now, since = origin))
            }
            settled = observeAfter(sentFrom, since = origin)
        }
        return Sequence(clicked, last, settled = settled)
    }

    private fun unreadable(): String = try {
        exclusive { read() }
        "stale_snapshot"
    } catch (e: Refused) { e.code }

    /** The button the caller saw, wherever it is in the tree now; null when it is gone, or moved or changed in any way. */
    private fun unchanged(origin: Screen, now: Screen, button: Node): Node? {
        val same = now.nodes.filter { it.copy(id = button.id) == button }
        // Another node that appears or goes shifts the ids behind it. Exact doubles cannot be told apart by anything else.
        return same.firstOrNull { it.id == button.id && origin.nodes.count { o -> o.copy(id = button.id) == button } == same.size }
            ?: same.singleOrNull()
    }

    /** As in [unseen], but by name and kind: ids shift when a button comes or goes, and here that alone is no reason to stop. */
    private fun unknownControls(origin: Screen, now: Screen): Boolean {
        fun buttons(screen: Screen) = screen.nodes.filter { "click" in it.actions && "type" !in it.actions }
        val before = buttons(origin)
        val after = buttons(now)
        val names = before.map { Triple(it.text, it.description, it.resource) }.toSet()
        val fresh = after.filter { Triple(it.text, it.description, it.resource) !in names }
        // One that only changed its name leaves as many of its kind as before.
        return fresh.size >= RENAMED ||
            fresh.any { f -> after.count { it.resource == f.resource } > before.count { it.resource == f.resource } }
    }

    /** [node] is same, changed or gone for the node a refused command named, null when it named none. */
    internal data class Refusal(val settled: Settled, val node: String?)

    /**
     * Observation only, after a command was refused because the screen was no longer [id]: the screen as it is
     * now, compared with the one [id] stood for. Nothing was sent and nothing is sent here; the caller decides
     * again. Null for an [id] that is spent or not one of the last few: then the caller has to look first.
     */
    internal fun observeRefused(id: String, nodeId: String?, maxMs: Long = 800L): Refusal? {
        val prior = synchronized(known) { known[id] } ?: return null
        return observed(maxMs) { now ->
            val before = nodeId?.let { prior.prints[it] }
            val after = before?.let { now.screen.nodes.firstOrNull { it.id == nodeId } }
            Refusal(compare(prior, now), when {
                before == null -> null
                after == null || now.screen.windowId != prior.window -> "gone"
                print(after).whole == before.whole -> "same"
                else -> "changed"
            })
        }
    }

    private fun <T> observed(maxMs: Long, unchanged: (Screen) -> Boolean = { false }, use: (Snapshot) -> T): T? = try {
        val start = System.nanoTime()
        fun next(): Screen {
            while (true) try {
                return exclusive { read() }
            } catch (e: Refused) {
                if (e.code !in MOVING || System.nanoTime() - start >= (maxMs + 700L) * 1_000_000L) throw e
                Thread.sleep(60)
            }
        }
        var last = next()
        val end = maxOf(start + maxMs * 1_000_000L, System.nanoTime() + 300_000_000L)
        while (System.nanoTime() < end) {
            awaitRevision(last.revision, minOf(150L, (end - System.nanoTime()) / 1_000_000L).coerceAtLeast(1L))
            val now = next()
            val same = now.windowId == last.windowId && now.nodes == last.nodes && now.keyboard == last.keyboard
            last = now
            if (same && (System.nanoTime() - start >= QUIET_MS * 1_000_000L || !unchanged(now))) break
        }
        // Published once: every id given out is one the caller gets to see.
        // A newer id the caller already holds stays the one in use while it still stands for this screen.
        use(exclusive {
            val held = latest?.takeIf { it.digest.contentEquals(fingerprint(last)) }?.id
            if (held == null) publishFull(last) else publishFull(last, held)
        })
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    } catch (_: Exception) { null }

    private fun compare(prior: Traces, snapshot: Snapshot): Settled {
        val now = snapshot.screen
        val windowChanged = now.windowId != prior.window
        val changed = if (now.truncated) emptyList() else now.nodes.filter { node ->
            node.text.isNotBlank() && !node.obscured && !node.clipped &&
                (windowChanged || prior.prints[node.id]?.text != print(node).text)
        }.map { it.text }
        // Another window has other nodes under the same ids, so states are compared in one window only.
        val states = if (now.truncated || windowChanged) emptyList() else now.nodes.filter { node ->
            val old = prior.prints[node.id]
            node.checked != null && !node.obscured && old?.checked != null && old.checked != node.checked &&
                old.resource == print(node).resource
        }
        fun controls(prints: Map<String, Print>) = buildMap { prints.forEach { (id, print) -> print.control?.let { put(id, it) } } }
        // A new window says so itself; here the ids look the same but no longer mean the same.
        val moved = !windowChanged && !now.truncated &&
            idsMoved(controls(prior.prints), controls(now.nodes.associate { it.id to print(it) }))
        return Settled(snapshot, stableDigest(now) != prior.stable, windowChanged, changed.take(16),
            changed.size > 16 || states.size > 16, states.take(16), moved, !windowChanged && !now.truncated && unseen(prior, now))
    }

    /**
     * Apps often replace a page without opening a window, and a list that scrolled shows other items in the same
     * places. One button that changes its name, or a field and a result that show other words, is not that.
     */
    private fun unseen(prior: Traces, now: Screen): Boolean {
        val buttons = now.nodes.filter { "click" in it.actions && "type" !in it.actions }
        if (buttons.any { node -> prior.prints[node.id].let { it?.control == null || it.resource != print(node).resource } }) return true
        return buttons.count { prior.prints[it.id]?.control != print(it).control } >= RENAMED
    }

    /** [before] receives the screen the command was checked against, for this call only. [also]: nodes it must have shown too. */
    internal fun executeWhile(command: Command, active: () -> Boolean, also: List<String> = emptyList(),
                              before: ((Screen) -> Unit)? = null): Outcome = try {
        exclusive { keepingUnsent(command.snapshotId) {
            checkRead()
            val proposal = !canControl()
            if (proposal && !(scrollOnly && command.action == "scroll") && (consent?.enabled() != true || command.action !in setOf("click", "type", "scroll")))
                throw Refused("read_only")
            val expected = consume(command.snapshotId, command.nodeId, also = also)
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
                    return@keepingUnsent try {
                        dispatch(expected, command) { active() && canRead() && lease() && !held() && !Thread.currentThread().isInterrupted }
                    } catch (error: Refused) { throw error }
                      catch (_: Exception) { Outcome("unknown", "delivery_failed") }
                }
                checkNotNull(consent).propose(command, labeled(expected, node), target, fingerprint(expected.copy(revision = 0)))
                return@keepingUnsent Outcome("pending_approval")
            }
            val allowed = { active() && canRead() && canControl() && !held() && !Thread.currentThread().isInterrupted }
            if (!allowed()) throw Refused("cancelled")
            try {
                dispatch(expected, command, allowed)
            } catch (e: Refused) {
                throw e
            } catch (_: Exception) {
                Outcome("unknown", "delivery_failed")
            }
        } }
    } catch (e: Refused) {
        Outcome("not_sent", e.code)
    }.let { if (it.outcome == "not_sent" && it.errorCode == "cancelled" && held()) it.copy(errorCode = "paused") else it }

    // A request that could not be sent did not use up the screen it was based on, so the caller
    // may correct it without reading again. The next command still compares the whole screen.
    private inline fun keepingUnsent(id: String, block: () -> Outcome): Outcome {
        val kept = latest?.takeIf { it.id == id }
        // The platform reports its own refusals as an outcome, the checks above it throw them.
        val outcome = try { block() } catch (e: Refused) { Outcome("not_sent", e.code) }
        if (outcome.outcome == "not_sent" && outcome.errorCode in UNSENT && latest == null) latest = kept
        spend(id, outcome)
        return outcome
    }

    // A screen that something was sent from is spent: asking with it again may repeat a command whose
    // answer got lost, so the refusal must not hand out a new id to repeat it with.
    private fun spend(id: String, outcome: Outcome) {
        if (outcome.outcome != "not_sent") synchronized(known) { known.remove(id) }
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
        val allowed = { gate.valid(item) && canRead() && !held() && !Thread.currentThread().isInterrupted }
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
                    dispatch(now, item.command, allowed)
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
