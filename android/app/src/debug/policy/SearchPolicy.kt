package com.coredoit.coredoit_android_use

import com.coredoit.coredoit_android_use.engine.contract.*

internal fun restrictSearch(cmd: Command, node: Node, target: String) {
    if (!searchAllowed(cmd, node, target)) throw Refused("outside_fixture_search")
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
