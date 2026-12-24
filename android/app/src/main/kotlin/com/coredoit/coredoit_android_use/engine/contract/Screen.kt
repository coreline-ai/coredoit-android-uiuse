package com.coredoit.coredoit_android_use.engine.contract

/** [checked] is on/off/partial for switches, checkboxes and radio buttons, null for anything else. */
data class Node(val id: String, val text: String, val description: String,
    val actions: List<String>, val bounds: String, val resource: String,
    val clipped: Boolean = false, val obscured: Boolean = false, val checked: String? = null)

/** Visible nodes of [now] whose on/off state differs from the same node in [before]. */
internal fun changedChecks(before: List<Node>, now: List<Node>): List<Node> {
    val prior = before.associateBy { it.id }
    return now.filter { node ->
        val old = prior[node.id]
        node.checked != null && !node.obscured && old?.checked != null &&
            old.resource == node.resource && old.checked != node.checked
    }
}

/**
 * Node ids are positions in the tree, so a control that appears or goes away can hand an id to its neighbour.
 * [before] and [now] name the controls that can be acted on, by id. True when an id stands for another control
 * that merely changed places; a control that only renamed itself does not count.
 */
internal fun <T> idsMoved(before: Map<String, T>, now: Map<String, T>): Boolean {
    val left = before.filter { (id, name) -> now[id] != name }.values.toSet()
    val moved = now.filter { (id, name) -> before[id] != name }.values.filterTo(HashSet()) { it in left }
    return moved.isNotEmpty() && before.any { (id, name) ->
        val held = now[id]
        held != null && held != name && (held in moved || name in moved)
    }
}

/**
 * [keyboard] is the box an on-screen keyboard covers, docked, floating or split, null when none does.
 * [behind] names the lists that have rows left behind a docked one: those rows are not in [nodes].
 */
data class Screen(val packageName: String, val windowId: Int, val revision: Long,
    val nodes: List<Node>, val truncated: Boolean, val keyboard: String? = null,
    val behind: List<String> = emptyList())

data class Snapshot(val snapshotId: String, val screen: Screen,
                    val previousScreenId: String? = null, val treeChanged: Boolean? = null,
                    /** Search only: the clickable item around a match, by the id of the match. */
                    val controls: Map<String, Node> = emptyMap(),
                    /** Search only: what can be scrolled when nothing matched. */
                    val lists: List<Node> = emptyList())

val SWIPE_DIRECTIONS = listOf("up", "down", "left", "right")

// value holds input text, logical scroll direction, or physical swipe direction.
data class Command(val action: String, val snapshotId: String, val nodeId: String,
    val value: String = "")

data class Outcome(val outcome: String, val errorCode: String? = null,
    val inputMethod: String? = null, val display: String? = null)

class Refused(val code: String) : Exception(code)

interface ScreenPort {
    fun read(): Screen
    /** Whether the target is the app in front, null when that cannot be told. A hint for the caller; every read and action checks for itself. */
    fun inFront(): Boolean? = null
    fun original(expected: Screen, id: String): String {
        val node = expected.nodes.singleOrNull { it.id == id && !it.obscured } ?: throw Refused("invalid_node")
        if (node.clipped) throw Refused("partial_text")
        return node.text.ifEmpty { node.description }
    }
    fun select(expected: Screen, id: String, raw: String, start: Int, end: Int,
               copy: Boolean, valid: () -> Boolean): Unit = throw Refused("unsupported_action")
    fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome
    // Wake on a revision change or timeout. Never wait on the UI thread.
    fun awaitChange(revision: Long, timeoutMs: Long)
}

/** Bound to the specific application selected on the phone. */
interface AppCommands {
    fun open(): Outcome
    fun back(): Outcome
    fun home(): Outcome
}

private val letters = java.security.SecureRandom()

/**
 * Names a screen, an image or a cursor for the caller, who sends it back unchanged. Only a few are ever
 * accepted at a time, and the session itself is protected by its own token, so 39 random bits are plenty; a
 * long one would cost the AI more to read and repeat than the answer around it. Starts with a letter and
 * leaves out what is easily misread.
 */
internal fun shortId(): String = CharArray(8) {
    (if (it == 0) "abcdefghjkmnpqrstuvwxyz" else "abcdefghjkmnpqrstuvwxyz23456789").let { set -> set[letters.nextInt(set.length)] }
}.concatToString()
