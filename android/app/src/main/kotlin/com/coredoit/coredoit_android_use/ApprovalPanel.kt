package com.coredoit.coredoit_android_use

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.text.LineBreakConfig
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.coredoit.coredoit_android_use.session.spokenNumber

/**
 * The middle of an approval dialog: [lead] (the number or the picture) always stays visible and only
 * the explanation scrolls. Use it as the dialog's single view, without setMessage: a dialog with both
 * gives up reserving room for its buttons, and on a low screen they end up outside the window.
 */
@SuppressLint("ViewConstructor")
internal class ApprovalPanel(context: Context, lead: View?, rows: List<Pair<String, CharSequence>>,
                             extra: View? = null) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()
    private val scroll = ScrollView(context)
    private var reserve = 0
    /** Room beside the text for the scroll bar, taken from the panel's own edge. The same on both sides, so the middle stays the middle. */
    private val gutter = dp(10)

    init {
        setPadding(dp(24) - gutter, dp(12), dp(24) - gutter, dp(4))
        val body = LinearLayout(context).apply { orientation = VERTICAL }
        for ((name, value) in rows) {
            if (name.isNotEmpty()) body.addView(text(context, name, 13f, CoredoitStyle.MUTED))
            body.addView(text(context, value, 15f, CoredoitStyle.INK).apply {
                setLineSpacing(3 * density, 1f)
                setPadding(0, dp(1), 0, dp(12))
            })
        }
        if (extra != null) body.addView(extra)
        scroll.addView(body)
        // The bar stays, so a cut-off explanation is never taken for all of it.
        scroll.isScrollbarFadingEnabled = false
        scroll.scrollBarStyle = View.SCROLLBARS_OUTSIDE_OVERLAY
        scroll.setPadding(gutter, 0, gutter, 0)
        if (lead != null) addView(lead)
        addView(scroll)
        arrange()
    }

    /** A low screen has no room above the text for the number, but plenty beside it. */
    private fun arrange() {
        val low = resources.configuration.screenHeightDp < 480
        orientation = if (low) HORIZONTAL else VERTICAL
        gravity = if (low) Gravity.CENTER_VERTICAL else Gravity.CENTER_HORIZONTAL
        if (childCount > 1) getChildAt(0).layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
            .apply { marginStart = gutter; marginEnd = gutter; if (!low) bottomMargin = dp(12) }
        scroll.layoutParams = if (low) LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            else LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        reserve = 0
        arrange()
    }

    /** A dialog keeps one row for its buttons. With large type they stack, so this panel gives up the rest. Call after show(). */
    fun yieldTo(dialog: AlertDialog) {
        val bar = dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.parent as? View ?: return
        val window = bar.parent as? ScrollView ?: return
        fun check() {
            val missing = bar.height + window.paddingTop + window.paddingBottom - window.height
            if (missing > 0 && window.height > 0 && height > 0) {
                reserve += missing
                requestLayout()
            }
        }
        window.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> post { check() } }
        bar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> post { check() } }
        post { check() }
    }

    override fun onMeasure(width: Int, height: Int) {
        val mode = MeasureSpec.getMode(height)
        super.onMeasure(width, if (reserve == 0 || mode == MeasureSpec.UNSPECIFIED) height
            else MeasureSpec.makeMeasureSpec((MeasureSpec.getSize(height) - reserve).coerceAtLeast(0), mode))
    }

    companion object {
        fun text(context: Context, value: CharSequence, size: Float, color: Int) = TextView(context).apply {
            text = value
            textSize = size
            setTextColor(color)
            // Korean breaks between words where the system can.
            if (Build.VERSION.SDK_INT >= 33) lineBreakWordStyle = LineBreakConfig.LINE_BREAK_WORD_STYLE_PHRASE
        }

        /** The number to compare, as large as the digits allow. It stops growing with the font setting before it would wrap. */
        fun number(context: Context, number: String) = LinearLayout(context).apply {
            val metrics = context.resources.displayMetrics
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(TextView(context).apply {
                text = "컴퓨터에 보이는 번호와\n같을 때만 승인하세요"
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(CoredoitStyle.INK)
            })
            addView(TextView(context).apply {
                text = number
                contentDescription = "연결 번호 ${spokenNumber(number)}"
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,
                    minOf(38 * context.resources.configuration.fontScale, 46f) * metrics.density)
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                letterSpacing = .08f
                maxLines = 1
                gravity = Gravity.CENTER
                setTextColor(CoredoitStyle.ACCENT)
            })
        }

        /** The app's name with its package beside it: names can be chosen freely, packages cannot. */
        fun app(label: String, name: String): CharSequence = SpannableStringBuilder(label).apply {
            if (name == label) return@apply
            val start = length
            append("  $name")
            for (span in listOf(ForegroundColorSpan(CoredoitStyle.MUTED), RelativeSizeSpan(.8f)))
                setSpan(span, start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
}
