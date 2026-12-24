package com.coredoit.coredoit_android_use.access

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo as Info
import android.view.accessibility.AccessibilityWindowInfo as Window
import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.text.Box

internal interface PasteRule {
    val target: String
    fun claim(screen: Screen, command: Command, focused: Boolean): Boolean
}

/** Synchronous worker-thread adapter. Accessibility callbacks only advance the revision. */
class AndroidScreenPort(target: String) : WindowPort(
    target = target,
    available = ControlService.Companion::ready,
    windowsProvider = { ControlService.instance?.windows.orEmpty() },
) {
    override fun inFront() = ControlService.instance?.rootInActiveWindow?.packageName?.let { it.toString() == target }
}

open class WindowPort(
    private val available: () -> Boolean,
    private val windowsProvider: () -> List<Window>,
    internal val target: String,
) : ScreenPort {
    internal var pasteScope: PasteRule? = null
    private companion object {
        private const val MAX_NODES = 256
        private const val MAX_DEPTH = 24
        private const val MAX_TEXT = 256
    }
    private val monitor = Object()
    @Volatile private var revision = 0L

    fun changed() {
        synchronized(monitor) {
            revision++
            monitor.notifyAll()
        }
    }

    override fun awaitChange(revision: Long, timeoutMs: Long) {
        synchronized(monitor) {
            if (this.revision == revision && timeoutMs > 0) {
                monitor.wait(timeoutMs.coerceAtMost(250L))
            }
        }
    }

    /** One readable window. Node ids start with the layer index: 0 = focused window. */
    private data class Layer(val id: Int, val bounds: Rect, val masks: List<Rect>)

    /** [seen] is the part of [bounds] between the system bars at its edges and above a docked keyboard. */
    private data class Focus(val id: Int, val bounds: Rect, val seen: Rect, val masks: List<Rect>,
                             val popups: List<Layer> = emptyList(), val keyboard: String? = null,
                             /** The keyboard is docked, so [seen] ends above it. */ val docked: Boolean = false) {
        fun layer(nodeId: String): Layer {
            val index = nodeId.substringBefore('.').toIntOrNull() ?: throw Refused("stale_snapshot")
            return if (index == 0) Layer(id, bounds, masks)
                   else popups.getOrNull(index - 1) ?: throw Refused("stale_snapshot")
        }
    }

    private fun Rect.box() = Box(left, top, right, bottom)
    private fun Box.rect() = Rect(l, t, r, b)

    private fun owner(window: Window): String? {
        val root = window.root ?: return null
        return try { root.packageName?.toString() } finally { if (Build.VERSION.SDK_INT < 33) root.recycle() }
    }

    private fun focus(withRoots: ((List<Info>) -> Unit)? = null): Focus {
        if (!available()) throw Refused("not_ready")
        val windows = windowsProvider()
        try {
            val apps = windows.filter { it.type == Window.TYPE_APPLICATION }
            val app = apps.singleOrNull { it.isFocused } ?: throw Refused("ambiguous_window")
            if (!app.isActive || !app.isFocused || app.isInPictureInPictureMode) {
                throw Refused("ambiguous_window")
            }
            val area = Rect().also(app::getBoundsInScreen)
            // Another application window is allowed only if it is an unfocused window of the
            // same app (tips, menus). Windows above the focused one are read as popup layers.
            val above = mutableListOf<Window>()
            for (other in apps) {
                if (other.id == app.id) continue
                if (other.isActive || other.isFocused || other.isInPictureInPictureMode ||
                    owner(other) != target) throw Refused("ambiguous_window")
                if (other.layer > app.layer && Rect().also(other::getBoundsInScreen).intersect(area)) {
                    above.add(other)
                }
            }
            above.sortBy { it.layer }
            val cover = coverOf(area.box(), app.layer, windows.filter {
                it.id != app.id && it.type != Window.TYPE_APPLICATION
            }.map {
                val bounds = Rect().also(it::getBoundsInScreen).box()
                OtherWindow(it.type, it.layer, it.isActive || it.isFocused, bounds,
                    if (it.type == Window.TYPE_INPUT_METHOD) touchParts(it, bounds) else listOf(bounds))
            })
            val masks = cover.masks.map { it.rect() }
            val popupRects = above.map { window -> Rect().also(window::getBoundsInScreen).apply { intersect(area) } }
            val popups = above.mapIndexed { index, window ->
                Layer(window.id, popupRects[index], masks + popupRects.drop(index + 1))
            }
            if (withRoots != null) {
                val roots = mutableListOf<Info>()
                try {
                    roots.add(app.root ?: throw Refused("no_screen"))
                    for (window in above) roots.add(window.root ?: throw Refused("no_screen"))
                } catch (e: Refused) {
                    if (Build.VERSION.SDK_INT < 33) roots.forEach { it.recycle() }
                    throw e
                }
                withRoots(roots)
            }
            val page = betweenBars(area.box(), cover.masks)
            val seen = aboveKeyboard(page, cover.keyboard)
            return Focus(app.id, area, seen.rect(), masks + popupRects, popups,
                cover.keyboard?.rect()?.flattenToString(), seen != page)
        } finally {
            if (Build.VERSION.SDK_INT < 33) windows.forEach { it.recycle() }
        }
    }

    private fun sensitive(info: Info): Boolean {
        if (info.isPassword || (Build.VERSION.SDK_INT >= 34 && info.isAccessibilityDataSensitive)) {
            return true
        }
        val type = info.inputType
        val variation = type and InputType.TYPE_MASK_VARIATION
        return when (type and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    private fun checked(info: Info): String? = when {
        !info.isCheckable -> null
        Build.VERSION.SDK_INT >= 36 -> when (info.checked) {
            Info.CHECKED_STATE_TRUE -> "on"
            Info.CHECKED_STATE_PARTIAL -> "partial"
            else -> "off"
        }
        else -> @Suppress("DEPRECATION") if (info.isChecked) "on" else "off"
    }

    private fun describe(info: Info, id: String, focus: Focus): Node? {
        val layer = focus.layer(id)
        if (info.windowId != layer.id || info.packageName?.toString() != target) {
            throw Refused("wrong_target")
        }
        if (!info.isVisibleToUser || sensitive(info)) return null
        val bounds = Rect().also(info::getBoundsInScreen)
        if (!bounds.intersect(layer.bounds) || !bounds.intersect(focus.seen) || layer.masks.any { it.contains(bounds) }) return null
        val actions = buildList {
            if (info.isEnabled && layer.masks.none { it.contains(bounds.centerX(), bounds.centerY()) }) {
                val supported = info.actionList.map { it.id }
                if (info.isClickable && Info.ACTION_CLICK in supported) add("click")
                if (info.isLongClickable && Info.ACTION_LONG_CLICK in supported) add("long_click")
                if (info.isScrollable && this@WindowPort is AndroidScreenPort &&
                    bounds.width() >= 128 && bounds.height() >= 128) add("swipe")
                if (info.isEditable && Info.ACTION_SET_TEXT in supported) add("type")
                if (info.isScrollable && (Info.ACTION_SCROLL_FORWARD in supported ||
                    Info.ACTION_SCROLL_BACKWARD in supported)) add("scroll")
            }
        }
        val content = info.text
        val description = info.contentDescription
        fun short(value: CharSequence?): String {
            val part = value?.take(MAX_TEXT)?.toString().orEmpty()
            return if (part.lastOrNull()?.isHighSurrogate() == true) part.dropLast(1) else part
        }
        return Node(id, short(content),
            short(description),
            actions, bounds.flattenToString(), info.viewIdResourceName.orEmpty().take(MAX_TEXT),
            (content?.length ?: 0) > MAX_TEXT || (description?.length ?: 0) > MAX_TEXT,
            layer.masks.any { Rect.intersects(it, bounds) }, checked(info))
    }

    /**
     * [info] says something, but all of it is behind the docked keyboard. Told by its place: Android calls
     * such a row not visible, just like one an app hides.
     */
    private fun behindKeyboard(info: Info, focus: Focus): Boolean {
        val bounds = Rect().also(info::getBoundsInScreen)
        return bounds.top >= focus.seen.bottom && bounds.intersect(focus.bounds) && says(info, 3)
    }

    private fun says(info: Info, depth: Int): Boolean {
        if (!info.text.isNullOrBlank() || !info.contentDescription.isNullOrBlank()) return true
        if (depth == 0) return false
        for (index in 0 until minOf(info.childCount, 8)) {
            val child = info.getChild(index) ?: continue
            try {
                if (says(child, depth - 1)) return true
            } finally { if (Build.VERSION.SDK_INT < 33) child.recycle() }
        }
        return false
    }

    private fun inspect(expected: Screen?, command: Command?, originalId: String? = null,
                        captureText: ((String) -> Unit)? = null,
                        selection: ((Info, () -> Boolean) -> Unit)? = null, allowed: () -> Boolean): Screen {
        if (!allowed()) throw Refused("unauthorized")
        val start = revision
        lateinit var roots: List<Info>
        val focus = focus { roots = it }
        val nodes = mutableListOf<Node>()
        val exclusions = focus.masks.toMutableList()
        var visited = 0
        var truncated = false
        var target: Info? = null
        val behind = mutableListOf<String>()
        fun visit(info: Info, id: String, depth: Int, list: String?) {
            val node = describe(info, id, focus)
            if (node == null) {
                if (list != null && list !in behind && focus.docked && behindKeyboard(info, focus)) behind.add(list)
                if (command?.action == "swipe" && info.isVisibleToUser) {
                    exclusions.add(Rect().also(info::getBoundsInScreen))
                }
                return
            }
            if (id == originalId) {
                if (node.obscured) throw Refused("unsafe_region")
                val raw = info.text?.takeIf { it.isNotEmpty() } ?: info.contentDescription ?: ""
                if (raw.length > 262144) throw Refused("partial_text")
                captureText?.invoke(raw.toString())
            }
            nodes.add(node)
            if (id == command?.nodeId) target = info
            for (index in 0 until info.childCount) {
                if (visited >= MAX_NODES || depth >= MAX_DEPTH) {
                    truncated = true
                    break
                }
                visited++
                val child = info.getChild(index) ?: continue
                try {
                    visit(child, "$id.$index", depth + 1, if ("scroll" in node.actions) id else list)
                } finally {
                    if (child !== target && Build.VERSION.SDK_INT < 33) child.recycle()
                }
            }
        }
        try {
            for ((index, root) in roots.withIndex()) {
                if (visited >= MAX_NODES) {
                    truncated = true
                    break
                }
                visited++
                visit(root, "$index", 0, null)
            }
            val result = Screen(this.target, focus.id, start, nodes, truncated, focus.keyboard, behind)
            if (expected != null && expected != result) throw Refused("stale_snapshot")
            val selected = target
            if (command != null) {
                val node = nodes.singleOrNull { it.id == command.nodeId }
                    ?: throw Refused("stale_snapshot")
                if (selected == null || !selected.refresh() ||
                    describe(selected, node.id, focus) != node) throw Refused("stale_snapshot")
                if (selection == null && command.action !in node.actions) throw Refused("unsupported_action")
            }
            if (focus() != focus || start != revision) throw Refused("stale_snapshot")
            if (!allowed()) throw Refused("unauthorized")
            if (command != null && selected != null) {
                if (selection != null) {
                    try {
                        selection(selected) { focus() == focus && allowed() }
                    } finally { changed() }
                } else if (command.action == "swipe") {
                    if (truncated) throw Refused("unsafe_gesture")
                    val bounds = Rect().also(selected::getBoundsInScreen)
                    // Only where the user sees it: a list that runs on behind a keyboard has its middle there.
                    if (!bounds.intersect(focus.layer(command.nodeId).bounds) || !bounds.intersect(focus.seen)) throw Refused("unsafe_gesture")
                    try {
                        dispatchSwipe(bounds, command.value, exclusions) {
                            focus { current ->
                                try {
                                    if (current.any { it.packageName?.toString() != this.target }) throw Refused("wrong_target")
                                } finally {
                                    if (Build.VERSION.SDK_INT < 33) current.forEach { it.recycle() }
                                }
                            }.also {
                                if (it != focus || revision != start) throw Refused("stale_snapshot")
                            }
                            if (!allowed()) throw Refused("unauthorized")
                        }
                    } finally {
                        changed()
                    }
                } else if (command.action == "type" && pasteScope != null) {
                    val clipboard = ControlService.instance?.getSystemService(ClipboardManager::class.java)
                        ?: throw Refused("not_ready")
                    if (!checkNotNull(pasteScope).claim(result, command, selected.isFocused))
                        throw Refused("paste_scope_or_focus")
                    if (!allowed()) throw Refused("unauthorized")
                    // Never read a previous clip, select existing text, or retry a write.
                    clipboard.setPrimaryClip(ClipData.newPlainText("Coredoit", command.value))
                    if (!selected.refresh() || !selected.isFocused ||
                        describe(selected, command.nodeId, focus) != nodes.single { it.id == command.nodeId } ||
                        focus() != focus || start != revision || !allowed()) throw Refused("paste_cancelled")
                    if (selected.actionList.none { it.id == Info.ACTION_PASTE })
                        throw Refused("paste_unavailable")
                    try {
                        if (!selected.performAction(Info.ACTION_PASTE)) throw IllegalStateException()
                    } finally {
                        changed()
                    }
                } else {
                    dispatch(selected, command)
                }
            }
            return result
        } finally {
            if (Build.VERSION.SDK_INT < 33) {
                if (roots.none { it === target }) target?.recycle()
                roots.forEach { it.recycle() }
            }
        }
    }

    private fun dispatch(info: Info, command: Command) {
        val action = when (command.action) {
            "click" -> Info.ACTION_CLICK
            "long_click" -> Info.ACTION_LONG_CLICK
            "type" -> Info.ACTION_SET_TEXT
            "scroll" -> when (command.value) {
                "forward" -> Info.ACTION_SCROLL_FORWARD
                "backward" -> Info.ACTION_SCROLL_BACKWARD
                else -> throw Refused("invalid_direction")
            }
            else -> throw Refused("unsupported_action")
        }
        if (info.actionList.none { it.id == action }) throw Refused("unsupported_action")
        val args = if (command.action == "type") Bundle().apply {
            putCharSequence(Info.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, command.value)
        } else null
        try {
            if (!info.performAction(action, args)) throw IllegalStateException()
        } finally {
            changed()
        }
    }

    override fun select(expected: Screen, id: String, raw: String, start: Int, end: Int,
                        copy: Boolean, valid: () -> Boolean) {
        val node = expected.nodes.singleOrNull { it.id == id && !it.obscured && it.text.isNotEmpty() }
            ?: throw Refused("invalid_node")
        inspect(expected,Command("select","",id),selection = { info, safe ->
            fun matches() = info.refresh() && info.isEnabled && info.text?.toString() == raw &&
                describe(info,id,focus()) == node && safe()
            if (!matches() || info.actionList.none { it.id == Info.ACTION_SET_SELECTION })
                throw Refused("unsupported_action")
            val args = Bundle().apply {
                putInt(Info.ACTION_ARGUMENT_SELECTION_START_INT,start)
                putInt(Info.ACTION_ARGUMENT_SELECTION_END_INT,end)
            }
            if (!info.performAction(Info.ACTION_SET_SELECTION,args) || !matches() ||
                info.textSelectionStart != start || info.textSelectionEnd != end)
                throw IllegalStateException("selection_unverified")
            if (copy && (info.actionList.none { it.id == Info.ACTION_COPY } ||
                    !safe() || !info.performAction(Info.ACTION_COPY)))
                throw IllegalStateException("copy_unverified")
        },allowed = valid)
    }

    override fun original(expected: Screen, id: String): String {
        var result: String? = null
        inspect(expected, null, id, { result = it }) { available() }
        return result ?: throw Refused("invalid_node")
    }

    override fun read(): Screen {
        // Android 10 can retain a freeform window after a task enters fullscreen.
        // Refresh only metadata, never retry a command or bypass the focus checks.
        if (this is AndroidScreenPort && Build.VERSION.SDK_INT == 29) {
            ControlService.refreshWindows(this)
        }
        return inspect(null, null) { true }
    }

    override fun perform(expected: Screen, command: Command, allowed: () -> Boolean): Outcome =
        try {
            inspect(expected, command, allowed = allowed)
            Outcome("sent", inputMethod = when {
                command.action != "type" -> null
                pasteScope != null -> "paste"
                else -> "set_text"
            })
        } catch (refused: Refused) {
            Outcome("not_sent", refused.code)
        } catch (_: RuntimeException) {
            Outcome("unknown", "delivery_uncertain")
        }
}
