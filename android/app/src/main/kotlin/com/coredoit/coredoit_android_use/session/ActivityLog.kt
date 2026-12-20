package com.coredoit.coredoit_android_use.session

import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Only server-defined names and categorical results. No arguments, identities or screen data. */
class ActivityLog {
    enum class Result(val label: String) { OK("성공"), SENT("전달 · 저장 미확인"), PENDING("승인 대기"), DENIED("거부"), FAILED("실패") }
    private val events = ArrayDeque<String>()
    private val time = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)
    private val tools = setOf("find_app","current_app","end_batch","launcher","frame","tap","drag","swipe_at","scroll_at","long_press","text_copy","text_select","observe", "text_read", "collect_text", "collect_next", "collect_stop", "status", "list_apps", "screen", "find", "wait", "click", "type",
        "scroll", "open_app", "home", "back", "long_click", "swipe", "switch_app", "screenshot", "ocr", "repeat", "ai")

    @Synchronized fun record(tool: String, result: Result) {
        if (tool !in tools) return
        if (events.size >= 20) events.removeLast()
        events.addFirst("${LocalTime.now().format(time)} android_$tool ${result.label}")
    }

    @Synchronized fun recent(): List<String> = events.toList()
}
