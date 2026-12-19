package com.coredoit.coredoit_android_use.localai

import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.advanced.Proposal
import java.io.File
import java.security.MessageDigest

object LocalModel {
    private val grammar = Regex("(click|scroll) (0|[1-9][0-9]?)")

    internal fun parse(raw: String, nodes: List<Node>): Proposal {
        if (raw.length > 32) throw Refused("invalid_proposal")
        if (raw.trim() == "stop") return Proposal("stop")
        val match = grammar.matchEntire(raw.trim()) ?: throw Refused("invalid_proposal")
        val (action, index) = match.destructured
        val node = nodes.getOrNull(index.toInt()) ?: throw Refused("invalid_node")
        if (action !in node.actions || node.id.isBlank() || nodes.count { it.id == node.id } != 1)
            throw Refused("invalid_action")
        return Proposal(action, node.id)
    }

    internal fun verify(dir: File, check: () -> Unit): File {
        val model = File(dir, "model.task")
        val checksum = File(dir, "model.sha256")
        if (!model.isFile || model.length() == 0L || checksum.length() !in 64L..66L)
            throw Refused("model_missing")
        val expected = checksum.readText().trim()
        val digest = MessageDigest.getInstance("SHA-256")
        model.inputStream().use { stream ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                check()
                val size = stream.read(buffer)
                if (size < 0) break
                digest.update(buffer, 0, size)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(expected, ignoreCase = true)) throw Refused("model_checksum")
        return model
    }
}
