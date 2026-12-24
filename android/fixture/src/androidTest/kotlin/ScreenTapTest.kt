package com.coredoit.fixture

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Reads the control app and presses by name while a session runs. `uiautomator` ends the session, because it turns
 * every accessibility service off. Arguments: tap = names separated by "|", pressed in order. Lab devices only.
 */
@RunWith(AndroidJUnit4::class)
class ScreenTapTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)

    private fun nodes(): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        fun collect(node: AccessibilityNodeInfo) {
            found += node
            for (i in 0 until node.childCount) node.getChild(i)?.let(::collect)
        }
        ui.windows.mapNotNull { it.root }.filter { it.packageName == APP }.forEach(::collect)
        return found
    }

    private fun title(node: AccessibilityNodeInfo) = (node.contentDescription ?: node.text ?: "").toString()

    // A connection number never leaves the device.
    private fun hidden(text: String) = text.replace(Regex("(\\d ?){6,}"), "<number>").replace('\n', '/').take(90)

    private fun seek(name: String): AccessibilityNodeInfo? {
        repeat(12) {
            nodes().filter { title(it).contains(name) && it.isVisibleToUser && it.isEnabled }
                .minByOrNull { title(it).length }?.let { return it }
            nodes().filter { it.isScrollable }.forEach {
                it.performAction(if (this.down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            }
            if (it == 5) down = !down
            SystemClock.sleep(350)
        }
        return null
    }
    private var down = true

    @Test fun press() {
        val names = InstrumentationRegistry.getArguments().getString("tap")
        assumeTrue(names != null)
        ui.serviceInfo = ui.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        for (name in names!!.split('|').filter { it.isNotBlank() }) {
            val node = seek(name)
            val done = node != null && (generateSequence(node) { it.parent }.firstOrNull { it.isClickable }
                ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true || touch(node))
            say("pressed $name: $done")
            check(done) { "not pressed: $name" }
            SystemClock.sleep(900)
        }
        say(nodes().filter { it.isVisibleToUser }.map { hidden(title(it)) }.filter { it.isNotBlank() }.distinct().joinToString("\n"))
    }

    // Some controls only answer a finger.
    private fun touch(node: AccessibilityNodeInfo): Boolean {
        val at = Rect().also(node::getBoundsInScreen)
        ui.executeShellCommand("input tap ${at.centerX()} ${at.centerY()}").close()
        return true
    }

    private fun say(line: String) = inst.sendStatus(0, Bundle().apply { putString("stream", "\n$line") })

    private companion object { const val APP = "com.coredoit.coredoit_android_use" }
}
