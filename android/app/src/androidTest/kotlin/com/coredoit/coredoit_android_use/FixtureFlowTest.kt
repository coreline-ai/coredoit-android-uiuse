package com.coredoit.coredoit_android_use

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import com.coredoit.coredoit_android_use.access.WindowPort
import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.mcp.LocalMcpServer
import com.coredoit.coredoit_android_use.mcp.LoopbackClient
import com.coredoit.coredoit_android_use.session.SessionManager
import com.coredoit.coredoit_android_use.session.AppCatalog
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Run on a dedicated emulator with :fixture installed. Never changes user settings. */
class FixtureFlowTest {
    @Test fun searchBothOrders() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val port = WindowPort({ true }, { automation.windows }, "com.coredoit.fixture")
        val grants = SessionManager({ it == "com.coredoit.fixture" }, clock = android.os.SystemClock::elapsedRealtime)
        // Exercise the MCP navigation contract without enabling an accessibility service.
        val commands = object : AppCommands {
            override fun open(): Outcome {
                instrumentation.targetContext.startActivity(Intent().setClassName(
                    "com.coredoit.fixture", "com.coredoit.fixture.MainActivity"
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return Outcome("sent")
            }
            override fun back() = navigate(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            override fun home() = navigate(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            private fun navigate(action: Int): Outcome {
                check(automation.rootInActiveWindow?.packageName?.toString() == "com.coredoit.fixture")
                check(automation.performGlobalAction(action))
                return Outcome("sent")
            }
        }
        val engine = ControlEngine(port, { grants.active }, { grants.control }, "com.coredoit.fixture", "Coredoit Fixture", commands = commands)
        val server = LocalMcpServer(engine)
        val client = LoopbackClient { grants.token }
        val info = automation.serviceInfo
        val before = info.flags
        info.flags = before or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = info
        automation.setOnAccessibilityEventListener {
            if (it.packageName == "com.coredoit.fixture" && it.eventType in setOf(
                    android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                    android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                    android.view.accessibility.AccessibilityEvent.TYPE_VIEW_SCROLLED)) port.changed()
        }
        try {
            grants.start("com.coredoit.fixture",true)
            server.start(grants::authorize)
            verifySearch(client, automation)
            if (InstrumentationRegistry.getArguments().getString("isolation") == "true") {
                val catalog = AppCatalog(instrumentation.targetContext)
                val other = "com.coredoit.fixture.other"
                val first = catalog.resolve("com.coredoit.fixture")
                val second = catalog.resolve(other)
                assertEquals(first.label, second.label)
                assertNotEquals(first.name, second.name)
                assertTrue(catalog.valid(second))
                try {
                    catalog.protect(other, true)
                    assertFalse(AppCatalog(instrumentation.targetContext).valid(second))
                    assertTrue(catalog.valid(first))
                    assertTrue(runCatching { catalog.resolve(other) }.isFailure)
                } finally {
                    catalog.protect(other, false)
                }
                instrumentation.targetContext.startActivity(Intent.makeMainActivity(second.component)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                automation.awaitPackage(other)
                assertEquals(other, automation.rootInActiveWindow.packageName.toString())
                val response = client.call("screen")
                assertEquals("wrong_target", response["errorCode"]?.jsonPrimitive?.content)
                assertFalse(response.containsKey("nodes"))
            }
        } finally {
            grants.stop()
            server.stop()
            automation.setOnAccessibilityEventListener(null)
            info.flags = before
            automation.serviceInfo = info
        }
    }
}
