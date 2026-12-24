package com.coredoit.coredoit_android_use.access

import android.graphics.Rect
import android.graphics.Region
import android.graphics.RegionIterator
import android.os.Build
import android.view.accessibility.AccessibilityWindowInfo as Window
import com.coredoit.coredoit_android_use.engine.contract.Refused
import com.coredoit.coredoit_android_use.text.Box

// Only for an inactive, unfocused system window clipped to the application bounds.
// A docked handle (e.g. Samsung Edge panel) covers a small part of one side.
internal fun isSideHandle(
    appWidth: Int, appHeight: Int, width: Int, height: Int, touchesSide: Boolean
): Boolean = touchesSide && width in 1..(appWidth / 20) && height in 1..(appHeight / 4)

// A full-width keyboard can end immediately above a separate navigation bar.
// Only a contiguous, thin, already validated bottom system bar counts.
internal fun isDockedIme(appWidth: Int, appBottom: Int, width: Int, bottom: Int,
                         navigationTop: Int?): Boolean =
    width == appWidth && (bottom == appBottom || bottom == navigationTop)

internal fun Box.clip(to: Box) = Box(maxOf(l, to.l), maxOf(t, to.t), minOf(r, to.r), minOf(b, to.b))
internal fun Box.around(other: Box) =
    Box(minOf(l, other.l), minOf(t, other.t), maxOf(r, other.r), maxOf(b, other.b))

/** A window that is not an application window, as Android reports it. [engaged]: active or focused. */
internal data class OtherWindow(val type: Int, val layer: Int, val engaged: Boolean, val bounds: Box,
                                /** Of a keyboard: the places inside [bounds] that take touches. */
                                val parts: List<Box> = listOf(bounds))

/** Every place of the app that is covered, and the one among them that is the keyboard. */
internal data class Cover(val masks: List<Box>, val keyboard: Box?)

/**
 * What a keyboard covers of the app: [keys] is the box around it. A floating one can leave the
 * navigation buttons at the bottom edge: that thin full-width [strip] is apart from the keys.
 */
internal data class Keyboard(val keys: Box, val strip: Box?)

internal fun keyboardOf(app: Box, parts: List<Box>): Keyboard? {
    val seen = parts.filter { it.overlaps(app) }.map { it.clip(app) }
    val strip = seen.singleOrNull {
        it.l == app.l && it.r == app.r && it.b == app.b && it.b - it.t <= (app.b - app.t) / 10
    }
    val keys = seen.filter { it != strip }
    if (keys.isEmpty()) return strip?.let { Keyboard(it, null) }
    return Keyboard(keys.reduce { a, b -> a.around(b) }, strip)
}

/**
 * The places of a keyboard window that take touches: a tap anywhere else reaches the app. Used only
 * where an image is made of the app window alone (14+). Before that a key drawn outside its touch
 * area could end up in the image, so the box around all of it counts.
 */
internal fun touchParts(window: Window, bounds: Box): List<Box> {
    if (Build.VERSION.SDK_INT < 34) return listOf(bounds)
    val places = RegionIterator(Region().also(window::getRegionInScreen))
    val rect = Rect()
    val parts = mutableListOf<Box>()
    while (places.next(rect)) parts.add(Box(rect.left, rect.top, rect.right, rect.bottom))
    return parts.ifEmpty { listOf(bounds) }
}

/** A thin system bar along one whole edge of the app, such as the status or the navigation bar. */
private fun isEdgeBar(app: Box, rect: Box): Boolean {
    val width = app.r - app.l
    val height = app.b - app.t
    val across = rect.l == app.l && rect.r == app.r && (rect.t == app.t || rect.b == app.b)
    val along = rect.t == app.t && rect.b == app.b && (rect.l == app.l || rect.r == app.r)
    return across && rect.b - rect.t <= height / 10 || along && rect.r - rect.l <= width / 10
}

/**
 * The part of [app] between its edge bars. An app that draws under them ends there for the user, so
 * content is cut at a bar exactly as at the edge of the window and is not covered by it. Anything
 * else in [masks], such as a keyboard or a handle, still covers.
 */
internal fun betweenBars(app: Box, masks: List<Box>): Box =
    masks.filter { isEdgeBar(app, it) }.fold(app) { seen, bar ->
        when {
            bar.l == app.l && bar.r == app.r ->
                if (bar.t == app.t) seen.copy(t = maxOf(seen.t, bar.b)) else seen.copy(b = minOf(seen.b, bar.t))
            bar.l == app.l -> seen.copy(l = maxOf(seen.l, bar.r))
            else -> seen.copy(r = minOf(seen.r, bar.l))
        }
    }

/**
 * The part of [seen] above a docked keyboard: one that spans it from side to side down to its bottom.
 * Many apps draw their page on behind it, so for the user the page ends there, as it does at a bar. A
 * floating or split keyboard, and one that leaves nothing of the app, still only covers.
 */
internal fun aboveKeyboard(seen: Box, keyboard: Box?): Box =
    if (keyboard != null && keyboard.l <= seen.l && keyboard.r >= seen.r && keyboard.b >= seen.b &&
        keyboard.t > seen.t && keyboard.t < seen.b) seen.copy(b = keyboard.t) else seen

/**
 * Only edge system bars, a side handle and an unfocused on-screen keyboard may cover the app.
 * Any other window above it refuses the whole screen.
 *
 * What is drawn between the halves of a split keyboard is unknown: the box around both counts as
 * covered.
 */
internal fun coverOf(app: Box, layer: Int, others: List<OtherWindow>): Cover {
    val width = app.r - app.l
    val height = app.b - app.t
    val masks = mutableListOf<Box>()
    val parts = mutableListOf<Box>()
    for (other in others) {
        if (other.engaged || other.type == Window.TYPE_SPLIT_SCREEN_DIVIDER) throw Refused("ambiguous_window")
        if (other.layer < layer || !other.bounds.overlaps(app)) continue
        val rect = other.bounds.clip(app)
        val w = rect.r - rect.l
        val h = rect.b - rect.t
        if (other.type == Window.TYPE_INPUT_METHOD && w > 0 && h > 0) {
            parts.addAll(other.parts)
            continue
        }
        val bar = isEdgeBar(app, rect)
        val handle = isSideHandle(width, height, w, h, rect.l == app.l || rect.r == app.r)
        if (other.type != Window.TYPE_SYSTEM || !bar && !handle) throw Refused("obscured_window")
        masks.add(rect)
    }
    val keyboard = keyboardOf(app, parts)
    masks.addAll(listOfNotNull(keyboard?.keys, keyboard?.strip))
    return Cover(masks, keyboard?.keys)
}
