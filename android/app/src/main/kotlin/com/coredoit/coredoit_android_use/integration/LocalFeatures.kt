package com.coredoit.coredoit_android_use.integration

import android.os.SystemClock
import com.coredoit.coredoit_android_use.access.*
import com.coredoit.coredoit_android_use.advanced.*
import com.coredoit.coredoit_android_use.capture.WindowCapture
import com.coredoit.coredoit_android_use.vision.OcrEngine
import com.coredoit.coredoit_android_use.multiapp.AppSwitcher
import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.session.*
import java.util.concurrent.atomic.AtomicBoolean

class LocalFeatures(
    private val grant: Grant,
    private val targets: Map<String, AppCatalog.Target>,
    initial: String,
    private val live: () -> Boolean,
    private val permitted: (AppCatalog.Target) -> Boolean,
    private val privateOnly: () -> Boolean = { false },
    private val audience: () -> Any? = { grant },
    private val bind: (AppCatalog.Target) -> ControlEngine,
    private val revoke: () -> Unit,
) {
    private val busy = AtomicBoolean()
    private val switcher = AppSwitcher(grant.apps, initial)
    @Volatile var active = initial
        private set
    @Volatile var engine = bind(targets.getValue(initial))
        private set

    fun pinned(name: String) = targets[name]
    val packages get() = targets.keys
    private val delivery = com.coredoit.coredoit_android_use.capture.PreviewDelivery(SystemClock::elapsedRealtime)
    fun discardImage() = delivery.clear()
    internal fun actionOwner(): Any? = audience()?.takeIf {
        privateOnly() && ((valid(Feature.BROWSE, active) && engine.canBrowse()) || autonomous())
    }

    /**
     * The owner chose full control together with image sharing for this app and session:
     * frames and coordinate actions run without a per-step prompt. Every window, sensitivity,
     * staleness, lock and time check still applies; only the human confirmation is skipped.
     */
    internal fun autonomous(): Boolean = engine.fullControl() && valid(Feature.IMAGE, active)
    internal fun textOwner(): Any? = audience()?.takeIf { valid(Feature.TEXT, active) }
    fun networkEligible(public: Boolean) = grant.features.all {
        it == Feature.TEXT || it == Feature.IMAGE || it == Feature.BROWSE || (!public && it == Feature.SWITCH)
    }

    fun image(id: String): ByteArray? {
        val pkg = active
        val recipient = audience() ?: throw Refused("cancelled")
        fun ok() = active == pkg && audience() == recipient && valid(Feature.IMAGE, pkg)
        if (!ok()) throw Refused("cancelled")
        if (autonomous()) {
            // No preview to wait for: return the checked frame in this call.
            delivery.clear()
            val data = serial { capture(id, Feature.IMAGE, { ok() }) { frame, _ -> WindowCapture.jpeg(frame) } }
            if (!ok()) {
                data.fill(0)
                throw Refused("cancelled")
            }
            return data
        }
        val data = delivery.request(id, recipient) { pending ->
            serial {
                capture(id, Feature.IMAGE, { pending() && ok() }) { frame, _ -> WindowCapture.jpeg(frame) }
            }
        }
        if (!ok()) {
            data?.fill(0)
            throw Refused("cancelled")
        }
        return data
    }

    internal fun launchable() = targets.values.filter {
        (it.name == active || valid(Feature.SWITCH,it.name)) && permitted(it)
    }

    fun alternatives() = targets.values.filter { it.name != active && permitted(it) }

    fun has(feature: Feature) = feature in grant.features
    fun <T> serial(block: () -> T): T {
        if (!busy.compareAndSet(false, true)) throw Refused("busy")
        try {
            if (!live()) throw Refused("cancelled")
            val result = block()
            if (!live()) throw Refused("cancelled")
            return result
        } finally { busy.set(false) }
    }

    private fun valid(feature: Feature, pkg: String) = live() &&
        grant.allows(grant, feature, pkg, SystemClock.elapsedRealtime()) &&
        permitted(targets.getValue(pkg))

    fun switchTo(pkg: String) {
        if (!valid(Feature.SWITCH, pkg)) throw Refused("blocked_app")
        // The current target may only be out of front (after back or home); bringing it back is open_app.
        if (active == pkg) throw Refused("already_active")
        discardImage()
        val next = targets.getValue(pkg)
        val ok = { valid(Feature.SWITCH, pkg) }
        try {
            val sent = switcher.switchTo(pkg, ok,
                { PlatformCommands(next, ok).open().outcome == "sent" },
                { ControlService.instance?.rootInActiveWindow?.packageName?.toString() })
            if (!sent || !ok()) throw Refused("transition_failed")
            val fresh = bind(next)
            // Wait out the transition before judging the switch; a still unreadable target revokes.
            if (!fresh.settle() || !ok()) throw Refused("transition_failed")
            active = pkg
            engine = fresh
        } catch (e: Exception) {
            revoke()
            throw Refused("transition_failed")
        }
    }

    fun <T> capture(id: String, feature: Feature, permittedNow: () -> Boolean = { true }, output: (Frame, List<Line>) -> T): T {
        val pkg = active
        val ok = { permittedNow() && valid(feature, pkg) && active == pkg }
        if (!ok()) throw Refused("cancelled")
        val snapshot = engine.consumeForCapture(id)
        val service = ControlService.instance ?: throw Refused("not_ready")
        val frame = WindowCapture.capture(service, snapshot, ok)
        try {
            val lines = if (feature == Feature.OCR) OcrEngine.recognize(frame, ok) else emptyList()
            val kind = if (feature == Feature.OCR) "인식한 문자" else "화면 이미지"
            if (!autonomous()) review("$kind 전송", "$pkg\n승인된 MCP 클라이언트(원격 포함)에 이 화면 한 장을 전송합니다. 민감한 정보가 보이면 거절하세요.",
                frame.bitmap, ok)
            if (!ok() || service.rootInActiveWindow?.packageName?.toString() != pkg)
                throw Refused("cancelled")
            val result = output(frame, lines)
            if (!ok()) throw Refused("cancelled")
            return result
        } finally { frame.bitmap.recycle() }
    }

    private val runner = com.coredoit.coredoit_android_use.automation.TaskRunner()
    private val queued = AtomicBoolean()
    fun queue() = queued.compareAndSet(false, true)

    fun perform(context: android.content.Context, feature: Feature, count: Int, goal: String, pkg: String) {
        try {
            serial {
                val ok = { active == pkg && valid(feature, pkg) && !Thread.currentThread().isInterrupted }
                check(ok() && engine.openApp(pkg).outcome == "sent")
                // Wait for the launched app, not a fixed delay against the manager screen.
                val deadline = SystemClock.elapsedRealtime() + 5000
                while (ok() && SystemClock.elapsedRealtime() < deadline) {
                    if (runCatching { engine.screen() }.isSuccess) break
                    Thread.sleep(100)
                }
                check(ok())
                if (feature == Feature.REPEAT) {
                    check(runner.run(java.util.UUID.randomUUID().toString(), count, ok) {
                        val snapshot = engine.screen()
                        val area = snapshot.screen.nodes.singleOrNull { "scroll" in it.actions }
                        if (area == null || snapshot.screen.truncated || !ok()) false
                        else {
                            val result = engine.execute(Command("scroll", snapshot.snapshotId, area.id, "forward"))
                            Thread.sleep(600)
                            result.outcome == "sent"
                        }
                    })
                } else {
                    check(feature == Feature.AI && goal.isNotBlank())
                    val snapshot = engine.screen()
                    val lines = if (has(Feature.OCR)) {
                        val frame = WindowCapture.capture(checkNotNull(ControlService.instance), snapshot, ok)
                        try { OcrEngine.recognize(frame, ok) } finally { frame.bitmap.recycle() }
                    } else emptyList()
                    val proposal = com.coredoit.coredoit_android_use.Lab.proposal(
                        context, goal, snapshot, lines, ok)
                    if (proposal.action == "stop") return@serial
                    val node = snapshot.screen.nodes.single { it.id == proposal.nodeId }
                    val action = proposal.action
                    check(action in setOf("click", "scroll") && action in node.actions && ok())
                    val label = node.text.ifBlank { node.description }.ifBlank { node.resource }
                    check(label.isNotBlank() && label.length <= 100 && label.none {
                        it.isISOControl() || it.category == CharCategory.FORMAT
                    })
                    review("기기 AI 제안 · $action", "$pkg\n$label\n${node.bounds}", null, ok)
                    val fresh = engine.screen()
                    check(ok() && snapshot.screen.copy(revision = 0) == fresh.screen.copy(revision = 0))
                    val cmd = Command(action, fresh.snapshotId, node.id, if (action == "scroll") "forward" else "")
                    check(engine.execute(cmd).outcome == "sent")
                }
            }
        } finally { queued.set(false) }
    }
}
