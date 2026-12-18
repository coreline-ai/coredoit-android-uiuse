package com.coredoit.coredoit_android_use

import android.content.Intent
import com.coredoit.coredoit_android_use.bridge.AppEntry
import android.provider.Settings
import android.view.WindowManager
import com.coredoit.coredoit_android_use.bridge.ControlApi
import com.coredoit.coredoit_android_use.bridge.ControlStatus
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

class MainActivity : FlutterActivity(), ControlApi {
    private val runtime get() = application as ControlApplication

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        ControlApi.setUp(flutterEngine.dartExecutor.binaryMessenger, this)
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        ControlApi.setUp(flutterEngine.dartExecutor.binaryMessenger, null)
        super.cleanUpFlutterEngine(flutterEngine)
    }

    override fun getStatus(reveal: Boolean) = runtime.status(reveal)

    override fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    override fun connectNetwork(callback: (Result<Unit>) -> Unit) = runtime.connectNetwork(callback)
    override fun connectFunnel(callback: (Result<Unit>) -> Unit) = runtime.connectNetwork(callback, true)
    override fun issueCode(callback: (Result<String>) -> Unit) = runtime.issueCode(callback)
    override fun approvePairing(id: String, callback: (Result<Unit>) -> Unit) =
        runtime.approvePairing(id, callback)
    override fun denyPairing(id: String, callback: (Result<Unit>) -> Unit) =
        runtime.denyPairing(id, callback)
    override fun setRemoteActions(enabled: Boolean, callback: (Result<Unit>) -> Unit) =
        runtime.setRemoteActions(enabled, callback)
    override fun approveAction(id: String, callback: (Result<Unit>) -> Unit) = runtime.approveAction(id, callback)
    override fun denyAction(id: String, callback: (Result<Unit>) -> Unit) = runtime.denyAction(id, callback)
    override fun revokeClient(callback: (Result<Unit>) -> Unit) = runtime.revokeClient(callback)
    override fun disconnectNetwork(callback: (Result<Unit>) -> Unit) = runtime.disconnectNetwork(callback)
    override fun forgetNetwork(callback: (Result<Unit>) -> Unit) = runtime.forgetNetwork(callback)

    override fun checkSetup(callback: (Result<Unit>) -> Unit) = runtime.checkSetup(callback)
    override fun openSetup(callback: (Result<Unit>) -> Unit) =
        callback(runCatching { openBrowser(runtime.setupUrl()) })
    override fun openNetworkLogin() = openBrowser(runtime.loginUrl())

    private fun openBrowser(address: String) {
        val uri = android.net.Uri.parse(address)
        val intent = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        check(runCatching { startActivity(intent) }.isSuccess) { "Browser unavailable" }
    }

    override fun listApps(callback: (Result<List<AppEntry>>) -> Unit) = runtime.listApps(callback)

    override fun setProtected(packageName: String, protect: Boolean, callback: (Result<Unit>) -> Unit) =
        runtime.setProtected(packageName, protect, callback)

    override fun startSession(target: String, control: Boolean, callback: (Result<ControlStatus>) -> Unit) =
        runtime.start(target, control, callback)

    override fun stopSession(callback: (Result<ControlStatus>) -> Unit) = runtime.stop(callback)
}
