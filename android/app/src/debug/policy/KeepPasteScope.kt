package com.coredoit.coredoit_android_use.access

import com.coredoit.coredoit_android_use.engine.contract.Command
import com.coredoit.coredoit_android_use.engine.contract.Screen

/** A local, explicit debug grant. Never infer consent from the remote type request. */
internal class KeepPasteScope private constructor(val title: String, val items: List<String>) : PasteRule {
    override val target = PACKAGE
    companion object {
        const val PACKAGE = "com.google.android.keep"
        private const val ID = "$PACKAGE:id/"
        private val safe = Regex("[가-힣A-Za-z0-9 ·.,_-]{1,48}")

        fun parse(spec: String?): KeepPasteScope? {
            if (spec == null || spec.length > 200) return null
            val parts = spec.split('|')
            if (parts.size !in 2..6 || parts.distinct().size != parts.size ||
                parts.any { it.isBlank() || it != it.trim() || !safe.matches(it) }) return null
            return KeepPasteScope(parts.first(), parts.drop(1))
        }
    }

    private val used = mutableSetOf<String>()

    @Synchronized override fun claim(screen: Screen, command: Command, focused: Boolean): Boolean {
        if (!focused || screen.truncated || screen.packageName != PACKAGE ||
            command.action != "type" || command.value !in items) return false
        val editor = screen.nodes.singleOrNull { it.resource == ID + "editable_title" } ?: return false
        val field = screen.nodes.singleOrNull { it.id == command.nodeId } ?: return false
        if (editor.text != title || field.resource != ID + "description" ||
            field.id.substringBeforeLast('.') != editor.id.substringBeforeLast('.') ||
            field.text.isNotEmpty() || "type" !in field.actions ||
            screen.nodes.any { it.resource == field.resource && it.text == command.value }) return false
        return used.add(command.value)
    }
}
