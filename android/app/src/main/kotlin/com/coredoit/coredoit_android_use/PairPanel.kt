package com.coredoit.coredoit_android_use

import android.app.AlertDialog
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import com.coredoit.coredoit_android_use.network.Link
import com.coredoit.coredoit_android_use.network.LinkOwner
import com.coredoit.coredoit_android_use.session.LinkedComputers.Kept
import com.coredoit.coredoit_android_use.session.PairPin
import com.coredoit.coredoit_android_use.session.TrustedClients

/**
 * The number that the owner types on a computer. Typing it there is the approval, so nothing has to be pressed here.
 * It takes computers only while it is in front, and the number leaves this window for the link process alone.
 * [done] is told once, with the computer's name when one was let in.
 */
internal class PairPanel(private val activity: MainActivity, private val done: (String?) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val pin = PairPin(SystemClock::elapsedRealtime)
    private var link = Link.View("starting")
    private var name: String? = null
    @Volatile private var closed = false
    private var notice: String? = null
    @Volatile private var once = false

    private val face = PairView(activity).apply { guest.setOnCheckedChangeListener { _, on -> once = on } }

    private val owner = object : LinkOwner {
        // Runs on the link's thread; the answer goes to the computer.
        override fun paired(key: String, name: String): LinkOwner.Paired {
            // The owner has just left this window, and would not hear of a computer saved now.
            val kept = if (closed) Kept.FAILED else activity.runtime.keepComputer(key, name, once)
            main.post { finish(kept, name) }
            return LinkOwner.Paired(when (kept) {
                Kept.SAVED, Kept.ONCE -> ""
                Kept.FULL -> "full"
                Kept.FAILED -> "failed"
            }, once = kept == Kept.ONCE)
        }

        override fun tried(left: Int, all: Int) {
            main.post {
                if (closed) return@post
                val changed = pin.tried(left, all)
                notice = when {
                    pin.number == null -> null
                    changed -> "번호가 맞지 않아 새 번호로 바꿨습니다. 직접 입력한 것이 아니면 이 창을 닫으세요."
                    else -> "번호가 맞지 않았습니다. 이 번호로 ${left}번 더 입력할 수 있습니다."
                }
                if (changed) activity.runtime.showNumber(pin.number)
                if (pin.number == null) endSoon()
                draw()
            }
        }

        override fun changed(view: Link.View) { main.post { link = view; draw() } }
    }

    private val box: AlertDialog = AlertDialog.Builder(activity, CoredoitStyle.THEME)
        .setTitle("컴퓨터 연결")
        .setView(face.panel)
        .setNegativeButton("닫기", null)
        .setNeutralButton("Wi-Fi 설정") { _, _ -> runCatching { activity.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) } }
        .create()

    fun show() {
        box.setCanceledOnTouchOutside(false)
        box.setOnDismissListener { close() }
        box.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        draw()
        box.show()
        CoredoitStyle.apply(box)
        face.panel.yieldTo(box)
        activity.runtime.beginPairing(pin.number, owner) { result ->
            if (!closed && result.isFailure) {
                link = Link.View("failed")
                draw()
            }
        }
        tick()
    }

    private fun tick() {
        if (closed || name != null) return
        if (pin.tick()) {
            notice = if (pin.number == null) null else "시간이 지나 새 번호로 바꿨습니다."
            activity.runtime.showNumber(pin.number)
            if (pin.number == null) endSoon()
        }
        draw()
        main.postDelayed({ tick() }, 500)
    }

    private fun finish(kept: Kept, computer: String) {
        if (closed) return
        pin.close()
        notice = when (kept) {
            Kept.SAVED -> "$computer 컴퓨터를 저장했습니다. 이제 앱을 골라 세션을 시작하면 번호 없이 연결됩니다."
            Kept.ONCE -> "$computer 컴퓨터를 이번만 연결합니다. 한 시간 안에 앱을 골라 세션을 시작하세요."
            Kept.FULL -> "번호는 맞지만 이미 ${TrustedClients.LIMIT}대를 저장했습니다. 이 창을 닫고 목록에서 하나를 지운 뒤 다시 연결하세요."
            Kept.FAILED -> "번호는 맞지만 이 기기에 저장하지 못했습니다. 저장 공간을 확인하고 다시 시도하세요."
        }
        name = computer.takeIf { kept == Kept.SAVED || kept == Kept.ONCE }
        draw()
        endSoon()
    }

    /** No number, no open port. The computer that tried last still has to read its answer. */
    private fun endSoon() { main.postDelayed({ activity.runtime.endPairing(owner) }, 1500) }

    private fun draw() {
        if (closed) return
        val number = pin.number?.takeIf { link.state == "open" }
        val left = (pin.remainingMs() + 999) / 1000
        face.number(number, "남은 시간 ${left / 60}분 ${left % 60}초")
        face.say(when {
            name != null -> "연결했습니다"
            number != null -> "컴퓨터의 Coredoit에 이 번호를 입력하세요"
            pin.number == null -> "번호를 더 받지 않습니다"
            link.state == "starting" -> "번호를 준비하고 있습니다"
            link.state == "no_wifi" -> "Wi-Fi에 연결되어 있지 않습니다"
            else -> "연결을 준비하지 못했습니다"
        }, notice ?: when {
            pin.number == null -> "여러 번 틀렸거나 10분이 지났습니다. 다시 하려면 이 창을 닫고 ‘컴퓨터 연결’을 누르세요. 직접 틀린 것이 아니면 같은 Wi-Fi의 다른 기기가 시도한 것입니다. 계속되면 휴대폰 핫스팟처럼 다른 Wi-Fi에서 연결하세요."
            link.state == "no_wifi" -> "아래 ‘Wi-Fi 설정’에서 컴퓨터와 같은 Wi-Fi에 연결한 뒤 다시 여세요."
            link.state == "failed" -> "이 창을 닫고 다시 시도하세요."
            else -> "두 기기가 같은 Wi-Fi에 있어야 합니다. 직접 연결하려는 컴퓨터에만 입력하세요."
        })
        // Neither the address nor the choice means anything once no computer can come.
        face.open(pin.number != null && link.state != "failed", link.address?.removeSuffix(":$PORT"))
    }

    /** Also when anything else comes to the front: a number is good only while its owner looks at it. */
    fun close() {
        if (closed) return
        closed = true
        pin.close()
        face.number(null, "")
        if (name == null) activity.runtime.endPairing(owner)
        runCatching { box.dismiss() }
        done(name)
    }

    private companion object { const val PORT = 28471 }
}
