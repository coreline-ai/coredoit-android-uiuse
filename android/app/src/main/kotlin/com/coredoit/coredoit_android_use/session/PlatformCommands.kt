package com.coredoit.coredoit_android_use.session

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import com.coredoit.coredoit_android_use.access.ControlService
import com.coredoit.coredoit_android_use.engine.contract.AppCommands
import com.coredoit.coredoit_android_use.engine.contract.Outcome

/** Opens an app as its launcher icon would: in its own task, so the Coredoit icon still leads back here. */
internal fun launcherIntent(app: android.content.ComponentName): Intent = Intent.makeMainActivity(app)
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)

class PlatformCommands(
    private val target: AppCatalog.Target,
    private val allowed: () -> Boolean
) : AppCommands {
    private fun denied() = Outcome("not_sent", "cancelled")

    override fun open(): Outcome {
        val service = ControlService.instance ?: return denied()
        if (!allowed()) return denied()
        return try {
            service.startActivity(launcherIntent(target.component))
            Outcome("sent")
        } catch (_: android.content.ActivityNotFoundException) {
            Outcome("not_sent", "unavailable")
        } catch (_: SecurityException) {
            Outcome("not_sent", "blocked_app")
        }
    }

    private fun navigate(action: Int): Outcome {
        val service = ControlService.instance ?: return denied()
        val root = service.rootInActiveWindow ?: return denied()
        val current = root.packageName?.toString()
        if (android.os.Build.VERSION.SDK_INT < 33) root.recycle()
        if (current != target.name || !allowed()) return denied()
        return if (service.performGlobalAction(action)) Outcome("sent")
            else Outcome("unknown", "navigation_failed")
    }

    override fun back() = navigate(AccessibilityService.GLOBAL_ACTION_BACK)
    override fun home() = navigate(AccessibilityService.GLOBAL_ACTION_HOME)
}
