package com.coredoit.coredoit_android_use.engine

import com.coredoit.coredoit_android_use.engine.contract.*
import java.util.UUID

class ActionConsent(private val clock: () -> Long,
                    private val fixtureSearchOnly: Boolean = false,
                    private val onRequest: (Request) -> Unit = {},
                    private val owner: () -> String?) {
    class Request(val id: String, val summary: String, val command: Command,
                  val fingerprint: ByteArray, val deadline: Long)
    private var grant: String? = null
    private var request: Request? = null
    private var approved: Request? = null
    private var until = 0L
    private var delivering = false
    private var result: String? = null

    @Synchronized fun enable(value: Boolean) {
        request = null
        result = null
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
        if (request != null && clock() >= checkNotNull(request).deadline) {
            request = null
            result = "expired"
        }
        return request
    }

    @Synchronized fun propose(cmd: Command, node: Node, target: String, fingerprint: ByteArray) {
        if (!enabled()) throw Refused("read_only")
        if (pending() != null || (approved != null && clock() < until)) throw Refused("busy")
        if (fixtureSearchOnly && !searchAllowed(cmd, node, target)) throw Refused("outside_fixture_search")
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
        result = "pending_approval"
        request = Request(UUID.randomUUID().toString(), "$target\n대상 「$label」 " + node.bounds + "\n$action",
            cmd, fingerprint, clock() + 60_000)
        onRequest(checkNotNull(request))
    }

    // Never use visible text alone to identify a field or result.
    private fun searchAllowed(cmd: Command, node: Node, target: String): Boolean {
        if (target != "com.coredoit.fixture" || node.id != cmd.nodeId) return false
        return when (node.resource) {
            "$target:id/search_query" -> cmd.action == "click" ||
                (cmd.action == "type" && cmd.value.matches(Regex("[가-힣A-Za-z0-9 ·-]{1,40}")))
            "$target:id/busan_row" -> cmd.action == "click" && node.text == "바다 연구소 · 부산"
            "$target:id/reset_search" -> cmd.action == "click" && node.text == "다시 검색"
            else -> false
        }
    }

    @Synchronized fun proposeLaunch(target: String) {
        if (fixtureSearchOnly) throw Refused("read_only")
        if (!enabled()) throw Refused("read_only")
        if (pending() != null || (approved != null && clock() < until)) throw Refused("busy")
        request = Request(UUID.randomUUID().toString(), "앱 실행\n$target",
            Command("open_app", "", "", target), ByteArray(0), clock() + 60_000)
        result = "pending_approval"
    }

    @Synchronized fun status(): String? {
        pending()
        if (approved != null && clock() >= until && !delivering) return "expired"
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
            result = outcome.errorCode ?: outcome.outcome
        }
    }
}
