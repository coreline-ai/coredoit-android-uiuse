package com.coredoit.coredoit_android_use

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.ViewGroup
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
        // Narrower on a small phone, so three buttons still fit side by side.
        val padH = ((if (context.resources.configuration.smallestScreenWidthDp < 400) 12 else 18) * density).toInt()
        val padV = (10 * density).toInt()
        // On a low screen stacked buttons would leave no room for the picture or number to check, so their type stops growing.
        if (context.resources.configuration.screenHeightDp < 480)
            for (which in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL))
                dialog.getButton(which)?.apply {
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, minOf(textSize, 14 * 1.3f * density))
                }
        // In line with the text above, apart from it and from each other. A low screen has no height to give away.
        val low = context.resources.configuration.screenHeightDp < 480
        val side = ((if (context.resources.configuration.smallestScreenWidthDp < 400) 12 else 24) * density).toInt()
        (dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.parent as? ViewGroup)
            ?.setPadding(side, ((if (low) 4 else 12) * density).toInt(), side, ((if (low) 6 else 18) * density).toInt())
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            (layoutParams as? ViewGroup.MarginLayoutParams)?.let { it.marginStart = (8 * density).toInt(); layoutParams = it }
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

    /** In the dialog's own theme, not the older one of the activity. The box sits at the first line, apart from the words. */
    fun checkbox(context: Context) = CheckBox(ContextThemeWrapper(context, THEME)).apply {
        val density = resources.displayMetrics.density
        textSize = 15f
        setTextColor(MUTED)
        buttonTintList = ColorStateList.valueOf(ACCENT)
        gravity = Gravity.TOP or Gravity.START
        setLineSpacing(3 * density, 1f)
        setPadding((8 * density).toInt(), (5 * density).toInt(), 0, (5 * density).toInt())
        filterTouchesWhenObscured = true
    }

    /** One subject of a dialog, set apart from the others. */
    fun card(density: Float): Drawable = pill(CANVAS, LINE, density)
}
