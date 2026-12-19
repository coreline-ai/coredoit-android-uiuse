package com.coredoit.coredoit_android_use

import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.engine.ActionConsent
import com.coredoit.coredoit_android_use.advanced.Line
import com.coredoit.coredoit_android_use.advanced.Proposal

// No device-lab target, prompts, clipboard policy or entry points in product builds.
internal object Lab {
    fun proposal(context: android.content.Context, goal: String, snapshot: Snapshot,
                 lines: List<Line>, valid: () -> Boolean): Proposal =
        throw Refused("not_available")

    const val restricted = false
    const val usb = false
    const val target = ""
    const val prepare = ""
    const val finish = ""
    const val extended = ""
    const val mode = ""
    val group = emptyList<String>()
    const val groupLabel = ""
    val policy: ((Command, Node, String) -> Unit)? = null
    fun present(item: ActionConsent.Request, valid: () -> Boolean, decide: (Boolean) -> Unit) = Unit
}

internal fun MainActivity.preparePrivate() = Unit
