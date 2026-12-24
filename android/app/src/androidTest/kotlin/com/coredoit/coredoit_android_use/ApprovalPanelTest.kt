package com.coredoit.coredoit_android_use

import android.app.AlertDialog
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import com.coredoit.coredoit_android_use.advanced.Feature
import com.coredoit.coredoit_android_use.session.AppCatalog
import com.coredoit.coredoit_android_use.session.approvalScope
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Emulator only: changes the display size and font. The number and both buttons must stay on screen in every shape. */
class ApprovalPanelTest {
    private val tools = InstrumentationRegistry.getInstrumentation()

    private fun shell(command: String) = tools.uiAutomation.executeShellCommand(command).let {
        ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText()
    }

    private fun views(view: View): Sequence<View> = sequenceOf(view) +
        if (view is ViewGroup) (0 until view.childCount).asSequence().flatMap { views(view.getChildAt(it)) } else emptySequence()

    /** Shown at full size: nothing of it is cut off by the window or by a parent. */
    private fun whole(view: View): Boolean {
        val seen = Rect()
        return view.isShown && view.width > 0 && view.getGlobalVisibleRect(seen) &&
            seen.width() == view.width && seen.height() == view.height
    }

    @Test fun everyListedAppHasASmallIconAndOthersHaveNone() {
        val catalog = AppCatalog(tools.targetContext)
        val names = catalog.list().map { it.packageName }
        assertTrue(names.isNotEmpty())
        var bytes = 0
        for (name in names) {
            val icon = checkNotNull(catalog.icon(name)) { name }
            val picture = checkNotNull(android.graphics.BitmapFactory.decodeByteArray(icon, 0, icon.size)) { name }
            assertEquals(96, picture.width)
            assertTrue("$name is empty", (0 until 96).any { picture.getPixel(it, 48) ushr 24 > 0 })
            bytes += icon.size
        }
        android.util.Log.i("ApprovalPanelTest", "아이콘 ${names.size}개, 평균 ${bytes / names.size}바이트")
        assertNull(catalog.icon("com.example.not.installed"))
    }

    @Test fun numberAndButtonsStayOnScreenInEveryShape() {
        assumeTrue(android.os.Build.HARDWARE.contains("ranchu"))
        val context = tools.targetContext
        val out = File(context.getExternalFilesDir(null), "approval").apply { deleteRecursively(); mkdirs() }
        val shapes = listOf("phone-portrait" to "1080x2400", "phone-landscape" to "2400x1080", "small-landscape" to "1280x720", "small-portrait" to "720x1280",
            "tablet-portrait" to "1200x1920", "tablet-landscape" to "1920x1200").filter { (name) ->
                InstrumentationRegistry.getArguments().getString("shapes")?.split(',')?.contains(name) ?: true }
        val density = mapOf("phone" to 420, "small" to 320, "tablet" to 280)
        val wrong = mutableListOf<String>()
        try {
            for ((name, size) in shapes) for (font in listOf("1.0", "1.3") + if (name.startsWith("small")) listOf("2.0") else emptyList()) {
                shell("wm size $size"); shell("wm density ${density.getValue(name.substringBefore('-'))}")
                shell("settings put system font_scale $font")
                SystemClock.sleep(1500)
                val activity = tools.startActivitySync(Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                var box: AlertDialog? = null
                tools.runOnMainSync {
                    val memory = CoredoitStyle.checkbox(activity).apply {
                        text = "이 컴퓨터 기억하기 · Mac mini\n다음부터 직접 시작한 세션에 번호 확인 없이 연결됩니다. 30일 동안 쓰지 않으면 끝나고, 언제든 지울 수 있습니다."
                    }
                    val panel = ApprovalPanel(activity, ApprovalPanel.number(activity, "482913"), listOf(
                        "사용할 앱" to ApprovalPanel.app("시계", "com.example.clock"),
                        "전환할 수 있는 앱" to "계산기 · 메모 · 캘린더",
                        "할 수 있는 일" to approvalScope(true, setOf(Feature.IMAGE, Feature.TEXT, Feature.SWITCH)),
                        "시간" to "약 30분 남음 · 세션 중지를 누르거나 화면을 끄면 바로 끝납니다."), memory)
                    box = AlertDialog.Builder(activity, CoredoitStyle.THEME).setView(panel).setTitle("컴퓨터 연결을 승인할까요?")
                        .setNegativeButton("거절", null).setPositiveButton("승인하고 앱 열기 (30초)", null).show()
                    CoredoitStyle.apply(box!!)
                    panel.yieldTo(box!!)
                }
                SystemClock.sleep(900)
                tools.runOnMainSync {
                    val dialog = box!!
                    val decor = dialog.window!!.decorView
                    val number = views(decor).filterIsInstance<TextView>().single { it.text.toString() == "482913" }
                    val config: Configuration = activity.resources.configuration
                    val state = listOf("번호" to number, "승인" to dialog.getButton(AlertDialog.BUTTON_POSITIVE),
                        "거절" to dialog.getButton(AlertDialog.BUTTON_NEGATIVE)).associate { it.first to whole(it.second) }
                    android.util.Log.i("ApprovalPanelTest", "$name x$font ${config.screenWidthDp}x${config.screenHeightDp}dp $state 줄=${number.lineCount}")
                    if (state.values.any { !it } || number.lineCount != 1) wrong += "$name x$font $state"
                    if (number.layout.getEllipsisCount(0) != 0 || number.layout.getLineWidth(0) > number.width + 1) wrong += "$name x$font 번호 잘림"
                    val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
                    decor.draw(Canvas(bitmap))
                    File(out, "$name-$font.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    dialog.dismiss()
                }
                // The same panel with a picture and three buttons: one screen shared after a look at it.
                val shot = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888).apply { eraseColor(CoredoitStyle.MINT) }
                val picture = ImageView(activity)
                tools.runOnMainSync {
                    val metrics = activity.resources.displayMetrics
                    picture.adjustViewBounds = true
                    picture.maxHeight = metrics.heightPixels / 2
                    picture.maxWidth = maxOf(metrics.widthPixels, metrics.heightPixels) * 2 / 5
                    picture.setImageBitmap(shot)
                    val panel = ApprovalPanel(activity, picture, listOf("" to "시계 · 연결된 AI에 이 사진을 보냅니다. 추가 허용 시 60초 안에 같은 위치의 변경된 내용도 2장까지 전송합니다. 탭은 별도 승인합니다."))
                    box = AlertDialog.Builder(activity, CoredoitStyle.THEME).setTitle("선택 영역 이미지 공유").setView(panel)
                        .setNegativeButton("거절", null).setPositiveButton("이번 한 번 허용", null).setNeutralButton("2장 더 허용", null).show()
                    CoredoitStyle.apply(box!!)
                    panel.yieldTo(box!!)
                }
                SystemClock.sleep(600)
                tools.runOnMainSync {
                    val dialog = box!!
                    val state = listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)
                        .map { whole(dialog.getButton(it)) } + (whole(picture) && picture.height > 100 * activity.resources.displayMetrics.density)
                    android.util.Log.i("ApprovalPanelTest", "$name x$font 사진과 버튼 $state ${picture.width}x${picture.height}")
                    if (state.any { !it }) wrong += "$name x$font 사진 $state"
                    val decor = dialog.window!!.decorView
                    val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
                    decor.draw(Canvas(bitmap))
                    File(out, "image-$name-$font.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    dialog.dismiss()
                }
                // The number to type on a computer: each subject stands apart, and the box apart from its words.
                val face = arrayOfNulls<PairView>(1)
                tools.runOnMainSync {
                    val view = PairView(activity).also { face[0] = it }
                    view.number("482913", "남은 시간 1분 48초")
                    view.say("컴퓨터의 Coredoit에 이 번호를 입력하세요", "두 기기가 같은 Wi-Fi에 있어야 합니다. 직접 연결하려는 컴퓨터에만 입력하세요.")
                    view.open(true, "192.168.0.148")
                    box = AlertDialog.Builder(activity, CoredoitStyle.THEME).setTitle("컴퓨터 연결").setView(view.panel)
                        .setNegativeButton("닫기", null).setNeutralButton("Wi-Fi 설정", null).show()
                    CoredoitStyle.apply(box!!)
                    view.panel.yieldTo(box!!)
                }
                SystemClock.sleep(600)
                for (part in listOf("pair", "pair-end")) {
                    // What the screen really shows, not a drawing of the views: check boxes look different in one.
                    if (part == "pair-end") SystemClock.sleep(400)
                    tools.uiAutomation.takeScreenshot().let { shot ->
                        File(out, "$part-$name-$font.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    }
                    tools.runOnMainSync {
                    val dialog = box!!
                    val decor = dialog.window!!.decorView
                    val guest = face[0]!!.guest
                    if (part == "pair") {
                        val dp = activity.resources.displayMetrics.density
                        val digits = views(decor).filterIsInstance<TextView>().single { it.text.toString() == "482 913" }
                        val state = listOf(digits, dialog.getButton(AlertDialog.BUTTON_NEGATIVE), dialog.getButton(AlertDialog.BUTTON_NEUTRAL)).map(::whole)
                        val choice = guest.parent as View
                        val above = (choice.parent as ViewGroup).let { it.getChildAt(it.indexOfChild(choice) - 1) }
                        val gap = (choice.top - above.bottom) / dp
                        android.util.Log.i("ApprovalPanelTest", "$name x$font 짝짓기 번호와 버튼 $state 칸 사이 ${gap}dp 상자와 글자 ${guest.paddingLeft / dp}dp 설명 폭 ${guest.width / dp}dp")
                        if (state.any { !it } || digits.lineCount != 1 || digits.layout.getLineWidth(0) > digits.width + 1) wrong += "$name x$font 짝짓기 $state"
                        if (digits.textSize < 30 * dp) wrong += "$name x$font 번호가 작음 ${digits.textSize / dp}"
                        if (gap < 12 || guest.paddingLeft < 7.5 * dp) wrong += "$name x$font 간격 $gap"
                        val pane = generateSequence(choice.parent) { it.parent }.filterIsInstance<ScrollView>().first()
                        if (pane.paddingRight < pane.verticalScrollbarWidth + 2 * dp) wrong += "$name x$font 스크롤 막대가 칸을 덮음"
                        if (guest.width < 110 * dp) wrong += "$name x$font 설명 폭 ${guest.width / dp}"
                    }
                    // The lower part of a low screen, seen after scrolling.
                    if (part == "pair") guest.requestRectangleOnScreen(Rect(0, 0, guest.width, guest.height), true)
                    else { dialog.dismiss(); activity.finish() }
                    }
                }
            }
        } finally {
            shell("wm size reset"); shell("wm density reset"); shell("settings put system font_scale 1.0")
        }
        assertTrue(wrong.toString(), wrong.isEmpty())
    }
}
