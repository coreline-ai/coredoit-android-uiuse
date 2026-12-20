package com.coredoit.coredoit_android_use.engine.contract

data class Node(val id: String, val text: String, val description: String,
    val actions: List<String>, val bounds: String, val resource: String,
    val clipped: Boolean = false, val obscured: Boolean = false)

data class Screen(val packageName: String, val windowId: Int, val revision: Long,
    val nodes: List<Node>, val truncated: Boolean)

data class Snapshot(val snapshotId: String, val screen: Screen,
                    val previousScreenId: String? = null, val treeChanged: Boolean? = null)

val SWIPE_DIRECTIONS = listOf("up", "down", "left", "right")

// value holds input text, logical scroll direction, or physical swipe direction.
data class Command(val action: String, val snapshotId: String, val nodeId: String,
    val value: String = "")

data class Outcome(val outcome: String, val errorCode: String? = null,
    val inputMethod: String? = null, val display: String? = null)

class Refused(val code: String) : Exception(code)

interface ScreenPort {
    fun read(): Screen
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
