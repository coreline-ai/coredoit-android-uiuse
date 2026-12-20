package com.coredoit.coredoit_android_use.engine

import com.coredoit.coredoit_android_use.engine.contract.*
import java.util.UUID

class ActionConsent(private val clock: () -> Long,
                    private val restrict: ((Command, Node, String) -> Unit)? = null,
                    private val onRequest: (Request) -> Unit = {},
                    private val owner: () -> String?) {
    class Request(val id: String, val summary: String, val command: Command,
                  val fingerprint: ByteArray, val deadline: Long)
    private var grant: String? = null
    private var request: Request? = null
    private var approved: Request? = null
    private var until = 0L
    private var version = 0L
    private var delivering = false
    private var result: String? = null
    private var display: String? = null

    @Synchronized fun remainingMs() = pending()?.let { (it.deadline - clock()).coerceAtLeast(0) }

    @Synchronized fun lastInput() = if (enabled()) display else null

    @Synchronized fun enable(value: Boolean) {
        version++
        delivering = false
        request = null
        result = null
        display = null
        approved = null
        grant = null
        if (value) grant = checkNotNull(owner())
    }

    @Synchronized fun enabled(): Boolean {
        if (grant == null || grant != owner()) {
            enable(false)
            return false
        }
        return true
    }

    @Synchronized fun pending(): Request? {
        if (!enabled()) return null
        if (approved != null && !delivering && clock() >= until) {
            approved = null
            result = "expired"
        }
        if (request != null && clock() >= checkNotNull(request).deadline) {
            request = null
            result = "expired"
        }
        return request
    }

    // An explicit browsing grant never authorizes arbitrary clicks, typing or swipes.
    // A pending approval temporarily locks dispatch, not the session's permission.
    @Synchronized fun browseGranted() = restrict == null && enabled()

    @Synchronized fun scrollLease(): (() -> Boolean)? {
        if (!browseGranted() || pending() != null || approved != null) return null
        val id = version
        return { synchronized(this) { enabled() && version == id && request == null && approved == null } }
    }

    @Synchronized fun propose(cmd: Command, node: Node, target: String, fingerprint: ByteArray) {
        if (!enabled()) throw Refused("read_only")
        if (pending() != null || approved != null) throw Refused("busy")
        restrict?.invoke(cmd, node, target)
        val label = node.text.ifBlank { node.description }.ifBlank { node.resource }
            .ifBlank { if (cmd.action == "scroll") "스크롤 영역" else "" }
        val unsafe = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]")
        if (label.isBlank() || label.length > 100 || unsafe.containsMatchIn(label) ||
            cmd.value.length > 128 || unsafe.containsMatchIn(cmd.value) ||
            (cmd.action == "type" && cmd.value.isBlank())) throw Refused("unsafe_preview")
        val action = when (cmd.action) {
            "click" -> "클릭"
            "scroll" -> if (cmd.value == "forward") "앞으로 스크롤" else "뒤로 스크롤"
            "type" -> "입력 내용 교체\n「" + cmd.value + "」"
            else -> throw Refused("read_only")
        }
        display = null
        result = "pending_approval"
        request = Request(UUID.randomUUID().toString(), "$target\n대상 「$label」 " + node.bounds + "\n$action",
            cmd, fingerprint, clock() + 60_000)
        onRequest(checkNotNull(request))
    }

    @Synchronized fun proposeLaunch(target: String) {
        if (restrict != null) throw Refused("read_only")
        if (!enabled()) throw Refused("read_only")
        if (pending() != null || approved != null) throw Refused("busy")
        request = Request(UUID.randomUUID().toString(), "앱 실행\n$target",
            Command("open_app", "", "", target), ByteArray(0), clock() + 60_000)
        onRequest(checkNotNull(request))
        display = null
        result = "pending_approval"
    }

    @Synchronized fun status(): String? {
        pending()
        return result
    }

    @Synchronized fun decide(id: String, accept: Boolean): Request? {
        val item = checkNotNull(pending()?.takeIf { it.id == id })
        request = null
        result = if (accept) "approved" else "denied"
        if (!accept) return null
        delivering = false
        approved = item
        until = clock() + 10_000
        return item
    }

    @Synchronized fun valid(item: Request) = enabled() && approved === item && clock() < until
    @Synchronized fun claim(item: Request): Boolean {
        if (delivering || !valid(item)) return false
        delivering = true
        return true
    }

    @Synchronized fun finish(item: Request, outcome: Outcome) {
        if (approved === item) {
            approved = null
            delivering = false
            display = if (item.command.action == "type") outcome.display else null
            result = outcome.errorCode ?: outcome.outcome
        }
    }
}
