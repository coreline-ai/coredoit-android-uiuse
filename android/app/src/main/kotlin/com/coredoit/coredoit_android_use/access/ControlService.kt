package com.coredoit.coredoit_android_use.access

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.accessibility.AccessibilityEvent
import com.coredoit.coredoit_android_use.session.SessionEnd.Reason

class ControlService : AccessibilityService() {
    companion object {
        @Volatile private var active: ControlService? = null
        @Volatile internal var onRevoked: ((Reason) -> Unit)? = null

        @Volatile private var boundPort: AndroidScreenPort? = null

        @Synchronized
        fun bindPort(port: AndroidScreenPort?) {
            val previous = boundPort
            boundPort = port
            previous?.changed()
            active?.let { service ->
                Handler(Looper.getMainLooper()).post {
                    if (active === service) service.updateFilter()
                }
            }
        }

        @Synchronized
        internal fun refreshWindows(port: AndroidScreenPort) {
            if (boundPort === port) active?.updateFilter()
        }

        val connected: Boolean get() = active != null
        internal val instance: ControlService? get() = active

        /** For the owner's screen only, after [ready] refused; null when nothing here explains it. */
        internal fun refusal(): Reason? {
            val service = active ?: return Reason.ACCESSIBILITY
            if (service.getSystemService(PowerManager::class.java)?.isInteractive != true) return Reason.SCREEN_OFF
            return Reason.LOCKED.takeIf { !ready() }
        }

        fun ready(): Boolean {
            val service = active ?: return false
            val lock = service.getSystemService(KeyguardManager::class.java) ?: return false
            return service.getSystemService(PowerManager::class.java)?.isInteractive == true &&
                !lock.isKeyguardLocked && !lock.isDeviceLocked && active === service
        }
    }

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF && active === this@ControlService) {
                onRevoked?.invoke(Reason.SCREEN_OFF)
            }
        }
    }

    private var registered = false

    private fun updateFilter() {
        serviceInfo = serviceInfo?.apply {
            packageNames = arrayOf(boundPort?.target ?: packageName)
        } ?: return
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (!registered) {
            // ACTION_SCREEN_OFF is a protected system-only broadcast.
            registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
            registered = true
        }
        if (active != null && active !== this) onRevoked?.invoke(Reason.ACCESSIBILITY)
        active = this
        updateFilter()
        boundPort?.changed()
    }

    private fun disconnect() {
        if (active === this) {
            active = null
            bindPort(null)
            onRevoked?.invoke(Reason.ACCESSIBILITY)
        }
        if (registered) {
            unregisterReceiver(screenOff)
            registered = false
        }
    }

    override fun onUnbind(intent: Intent): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val port = boundPort ?: return
        if (active !== this || event == null || event.packageName?.toString() != port.target) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> port.changed()
        }
    }
    override fun onInterrupt() = Unit
}
