package com.coredoit.coredoit_android_use

import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.widget.CheckBox
import android.widget.TextView

/** Device dialogs follow the Flutter panel palette (lib/panel.dart). Styling only; no behaviour. */
internal object CoredoitStyle {
    const val CANVAS = 0xff0d0f12.toInt()
    const val SURFACE = 0xff191c22.toInt()
    const val INK = 0xfff7f7f4.toInt()
    const val ACCENT = 0xffffd400.toInt()
    const val MUTED = 0xffacb3c2.toInt()
    const val MINT = 0xff61e6bf.toInt()
    const val LINE = 0x18f7f7f4

    /** Dark alert base theme; [apply] then paints it in the app colours. */
    val THEME = android.R.style.Theme_Material_Dialog_Alert

    private fun pill(fill: Int, stroke: Int?, density: Float) = GradientDrawable().apply {
        cornerRadius = 12 * density
        setColor(fill)
        if (stroke != null) setStroke((1 * density).toInt().coerceAtLeast(1), stroke)
    }

    /** Call after show(): window, title, message and buttons take the panel look. */
    fun apply(dialog: AlertDialog) {
        val context = dialog.context
        val density = context.resources.displayMetrics.density
        dialog.window?.setBackgroundDrawable(GradientDrawable().apply {
            cornerRadius = 20 * density
            setColor(SURFACE)
            setStroke((1 * density).toInt().coerceAtLeast(1), LINE)
        })
        val titleId = context.resources.getIdentifier("alertTitle", "id", "android")
        if (titleId != 0) dialog.findViewById<TextView>(titleId)?.apply {
            setTextColor(INK)
            textSize = 19f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        dialog.findViewById<TextView>(android.R.id.message)?.apply {
            setTextColor(INK)
            textSize = 15f
            setLineSpacing(4 * density, 1f)
        }
        val padH = (18 * density).toInt()
        val padV = (10 * density).toInt()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            isAllCaps = false
            setTextColor(CANVAS)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = pill(ACCENT, null, density)
            setPadding(padH, padV, padH, padV)
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
            isAllCaps = false
            setTextColor(MUTED)
            background = pill(Color.TRANSPARENT, LINE, density)
            setPadding(padH, padV, padH, padV)
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.apply {
            isAllCaps = false
            setTextColor(MINT)
            background = pill(Color.TRANSPARENT, LINE, density)
            setPadding(padH, padV, padH, padV)
        }
    }

    /** A pairing number must be confirmed within 30 seconds: one haptic tick and the notification
     * tone, so the request is noticed. No permission; a muted device stays silent. */
    fun announce(dialog: AlertDialog) {
        val decor = dialog.window?.decorView ?: return
        decor.post {
            runCatching {
                // LONG_PRESS maps to a vibration on nearly every device (CONFIRM needs API 30 and a haptic map).
                decor.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            }
        }
        runCatching {
            android.media.RingtoneManager.getRingtone(dialog.context,
                android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION))?.play()
        }
    }

    fun checkbox(box: CheckBox) {
        box.setTextColor(MUTED)
        box.buttonTintList = ColorStateList.valueOf(ACCENT)
    }

    /** The comparison number stands out: accent colour, larger monospaced digits. */
    fun emphasize(message: String, token: String): CharSequence {
        val text = SpannableStringBuilder(message)
        val start = message.indexOf(token)
        if (token.isEmpty() || start < 0) return text
        val end = start + token.length
        for (span in listOf(ForegroundColorSpan(ACCENT), RelativeSizeSpan(1.8f),
                StyleSpan(Typeface.BOLD), TypefaceSpan("monospace"))) {
            text.setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return text
    }
}
