package com.coredoit.coredoit_android_use.session

/**
 * Why the last session or private wait ended, for the owner's screen only. Kept in memory: a category,
 * the app's label and the time. It never carries screen content and grants nothing.
 */
internal class SessionEnd(private val now: () -> Long = System::currentTimeMillis,
                          private val onEnd: (reason: Reason, label: String, minutes: Int) -> Unit = { _, _, _ -> }) {
    enum class Reason { USER, AI, EXPIRED, SCREEN_OFF, LOCKED, ACCESSIBILITY, APP_CHANGED, NETWORK, INTERRUPTED }

    private var open: Pair<String, Int>? = null
    private var last: Map<String, Any>? = null

    @Synchronized fun begin(label: String, minutes: Int) {
        open = label to minutes
        last = null
    }

    /** The first reason wins; later clean-up of the same session cannot replace it. */
    @Synchronized fun end(reason: Reason) {
        val (label, minutes) = open ?: return
        open = null
        last = mapOf("endReason" to reason.name, "endLabel" to label, "endMinutes" to minutes, "endedAt" to now())
        onEnd(reason, label, minutes)
    }

    /** A start that failed already told the owner why; it is not an ended session. */
    @Synchronized fun drop() { open = null }

    @Synchronized fun last(): Map<String, Any> = last.orEmpty()
}

/** The notification for the owner who is not looking at this app: why it ended and what to do. Null when they ended it themselves. */
internal fun endNotice(reason: SessionEnd.Reason, minutes: Int): Pair<String, String>? = when (reason) {
    SessionEnd.Reason.USER -> null
    SessionEnd.Reason.AI -> "AI가 작업을 마치고 끝냈습니다" to "결과는 AI의 답변에서 확인하세요."
    SessionEnd.Reason.EXPIRED -> "정해진 시간 ${minutes}분이 지나 끝났습니다" to "계속하려면 앱을 열어 다시 시작하세요."
    SessionEnd.Reason.SCREEN_OFF -> "화면이 꺼져 끝났습니다" to "세션 중에는 전원 버튼을 누르지 마세요."
    SessionEnd.Reason.LOCKED -> "화면이 잠겨 끝났습니다" to "잠금을 푼 뒤 다시 시작하세요."
    SessionEnd.Reason.ACCESSIBILITY -> "접근성 서비스가 꺼져 끝났습니다" to "접근성 설정에서 다시 켜세요."
    SessionEnd.Reason.APP_CHANGED -> "선택한 앱이 바뀌어 끝났습니다" to "앱을 다시 선택하세요."
    SessionEnd.Reason.NETWORK -> "사설망 연결이 끊겨 끝났습니다" to "연결을 확인하고 다시 시작하세요."
    SessionEnd.Reason.INTERRUPTED -> "연결이나 앱 전환을 확인하지 못해 끝났습니다" to "앱을 열어 다시 시작하세요."
}
