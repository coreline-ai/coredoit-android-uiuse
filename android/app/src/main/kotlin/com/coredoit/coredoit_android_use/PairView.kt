package com.coredoit.coredoit_android_use

import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.coredoit.coredoit_android_use.session.PairPin
import com.coredoit.coredoit_android_use.session.spokenNumber

/** What the pairing dialog shows. [PairPanel] decides when. */
internal class PairView(private val context: Context) {
    private val density = context.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()
    private fun text(size: Float, color: Int, value: String = "") = ApprovalPanel.text(context, value, size, color)
        .apply { setLineSpacing(3 * density, 1f) }

    // On a low screen the number stands beside the explanation, and neither may push the other out.
    private val low = context.resources.configuration.screenHeightDp < 480
    private val column = minOf(context.resources.configuration.screenWidthDp - 96, 480) * if (low) .4f else 1f

    private val caption = text(14f, CoredoitStyle.INK).apply {
        gravity = Gravity.CENTER
        if (low) maxWidth = dp(column.toInt())
    }
    private val digits = TextView(context).apply {
        // Seven characters across that width, however large the type is set: this is as large as they fit.
        setTextSize(TypedValue.COMPLEX_UNIT_PX, minOf(column / 4.9f, 84f) * density)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        maxLines = 1
        gravity = Gravity.CENTER
        setTextColor(CoredoitStyle.ACCENT)
        // A screen reader reads it out. Other accessibility services, this app's own one among them, do not get it.
        if (Build.VERSION.SDK_INT >= 34) setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
    }
    private val time = text(14f, CoredoitStyle.MUTED).apply { gravity = Gravity.CENTER }
    private val news = text(15f, CoredoitStyle.INK).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val address = text(17f, CoredoitStyle.INK)
    private val hint = text(13f, CoredoitStyle.MUTED, "컴퓨터에 이 기기가 보이지 않을 때 입력하세요.")
    val guest = CoredoitStyle.checkbox(context).apply {
        text = SpannableStringBuilder("이번만 연결").apply {
            setSpan(ForegroundColorSpan(CoredoitStyle.INK), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val start = length
            append("\n저장하지 않습니다. 다음에 시작하는 세션 하나가 끝나면 이 컴퓨터를 잊습니다.")
            setSpan(RelativeSizeSpan(13f / 15), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun card(vararg rows: View, side: Int = 14) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = CoredoitStyle.card(density)
        setPadding(dp(side), dp(12), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(14) }
        rows.forEach { addView(it, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
    }

    private val place = card(text(13f, CoredoitStyle.MUTED, "이 기기 주소"), address, hint)
    // The drawing of a check box has its own margin, so its card needs less.
    private val choice = card(guest, side = 6)

    val panel = ApprovalPanel(context, LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        for (view in listOf(caption, digits, time)) addView(view)
    }, emptyList(), LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        for (view in listOf(news, place, choice)) addView(view)
    })

    private fun set(view: TextView, value: String) { if (view.text.toString() != value) view.text = value }
    private fun show(view: View, on: Boolean) { view.visibility = if (on) View.VISIBLE else View.GONE }

    fun say(title: String, detail: String) {
        set(caption, title)
        set(news, detail)
    }

    fun number(value: String?, left: String) {
        show(digits, value != null)
        show(time, value != null)
        set(digits, value?.let(PairPin::shown).orEmpty())
        digits.contentDescription = value?.let { "연결 번호 ${spokenNumber(it)}" }
        set(time, left)
    }

    /** [taking] computers: where they find this device, and whether the next one is kept. */
    fun open(taking: Boolean, at: String?) {
        show(place, taking)
        show(choice, taking)
        set(address, at ?: "Wi-Fi에 연결하면 표시됩니다.")
        show(hint, at != null)
    }
}
