package com.coredoit.coredoit_android_use.session

/** One foreground activity, one pending request. This never carries a credential. */
internal class SessionPreparation(private val clock: () -> Long) {
    data class Request(val control: Boolean, val epoch: Long, val expires: Long)
    private var pending: Request? = null

    fun prepare(scope: String?, idle: Long?): String {
        if (idle == null) return "session_active"
        if (scope != "read" && scope != "control") return "invalid_scope"
        val now = clock()
        if (pending?.let { now < it.expires && it.epoch == idle } == true) return "busy"
        pending = Request(scope == "control", idle, now + 60_000)
        return "ready"
    }

    fun take() = pending.also { pending = null }
    fun valid(request: Request, idle: Long?) = request.epoch == idle && clock() < request.expires
}
