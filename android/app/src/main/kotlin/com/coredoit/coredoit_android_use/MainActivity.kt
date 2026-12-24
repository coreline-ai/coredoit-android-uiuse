package com.coredoit.coredoit_android_use

import com.coredoit.coredoit_android_use.advanced.Feature
import com.coredoit.coredoit_android_use.session.SessionManager
import com.coredoit.coredoit_android_use.update.ReleaseCheck
import com.coredoit.coredoit_android_use.automation.Reminders
import android.content.Intent
import com.coredoit.coredoit_android_use.bridge.AppEntry
import android.provider.Settings
import android.view.WindowManager
import com.coredoit.coredoit_android_use.bridge.ControlApi
import com.coredoit.coredoit_android_use.bridge.ControlStatus
import com.coredoit.coredoit_android_use.bridge.FlutterError
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

class MainActivity : FlutterActivity(), ControlApi {
    internal val runtime get() = application as ControlApplication
    internal var privatePrompt: android.app.AlertDialog? = null

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (hasWindowFocus()) preparePrivate()
    }

    // Debug onboarding only. An explicit intent can display the question, never answer it.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) preparePrivate()
    }

    internal val preparation = com.coredoit.coredoit_android_use.session.SessionPreparation(
        android.os.SystemClock::elapsedRealtime)

    override fun onResume() {
        super.onResume()
        UsbApprovalProvider.foreground = this
    }

    private var pairing: PairPanel? = null

    override fun onPause() {
        privatePrompt?.dismiss()
        pairing?.close()
        updateOffer = null
        launchPicker = null
        preparation.take()
        if (UsbApprovalProvider.foreground === this) {
            UsbApprovalProvider.foreground = null
            UsbApprovalProvider.dialog?.dismiss()
        }
        super.onPause()
    }

    private fun review(name: String, reply: io.flutter.plugin.common.MethodChannel.Result) {
        val owner = runtime.inventoryOwner(name)
        if (owner == null || !hasWindowFocus()) {
            reply.error("expired", null, null)
            return
        }
        runtime.listApps { result ->
            val apps = result.getOrNull()?.filterNot { it.fixed || it.protectedApp }
            if (apps.isNullOrEmpty() || isFinishing || isDestroyed || !hasWindowFocus() ||
                runtime.inventoryOwner(name) != owner) {
                reply.error("expired", null, null)
                return@listApps
            }
            val message = "$name 서비스가 60초 이내에 한 번 조회할 수 있습니다. 보호된 앱은 제외됩니다. 제어 대상은 바뀌지 않습니다.\n\n" +
                apps.joinToString("\n\n") { "${it.label}\n${it.packageName}" }
            val box = android.app.AlertDialog.Builder(this, CoredoitStyle.THEME)
                .setTitle("앱 ${apps.size}개의 이름과 패키지명 공유")
                .setMessage(message)
                .setNegativeButton("취소", null)
                .setPositiveButton("한 번 허용") { _, _ ->
                    val ok = runtime.shareOnce(name, owner, apps)
                    android.widget.Toast.makeText(this,
                        if (ok) "60초 안에 AI에 앱 목록을 요청하세요." else "연결이 만료됐습니다.",
                        android.widget.Toast.LENGTH_LONG).show()
                }.create()
            box.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            box.show()
            CoredoitStyle.apply(box)
            box.getButton(android.app.AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
            reply.success(null)
        }
    }

    // The consent result never crosses the platform channel and is never written to disk.
    private var onProjection: ((Intent?) -> Unit)? = null
    private val screenRequest = 4813

    @Deprecated("Activity result forwarded to FlutterActivity for other requests")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != screenRequest) {
            super.onActivityResult(requestCode, resultCode, data)
            return
        }
        val finish = onProjection
        onProjection = null
        finish?.invoke(data?.takeIf { resultCode == RESULT_OK && !isFinishing && !isDestroyed })
    }

    private fun startOptions(target: String, control: Boolean, features: Set<Feature>, apps: Set<String>,
                             startPrivate: Boolean, minutes: Int,
                             reply: io.flutter.plugin.common.MethodChannel.Result) {
        val idle = checkNotNull(runtime.idleEpoch())
        val projection = android.os.Build.VERSION.SDK_INT < 34 && Feature.IMAGE in features
        fun start(data: Intent?) {
            if ((projection && data == null) || runtime.idleEpoch() != idle) {
                reply.error("cancelled", null, null)
                return
            }
            runtime.start(target, control, { result ->
                val epoch = idle + 1
                fun ready() {
                    // A saved computer needs nothing here: the session itself opens the way for it. The wish is
                    // kept, for an owner who goes back to the previous way.
                    if (!startPrivate || !runtime.previousWay) {
                        runtime.saveLastSettings(target, control, features, apps, startPrivate, minutes)
                        return reply.success(null)
                    }
                    runtime.connectNetwork({ connected ->
                        if (connected.isSuccess) {
                            runtime.saveLastSettings(target, control, features, apps, true, minutes)
                            reply.success(null)
                        } else {
                            runtime.stopIfCurrent(epoch, null)
                            reply.error("private_failed", null, null)
                        }
                    }, expectedEpoch = epoch)
                }
                if (result.isFailure) reply.error("failed", null, null)
                else if (data == null) ready()
                else try {
                    check(runtime.imageActive(epoch))
                    startForegroundService(Intent(this, com.coredoit.coredoit_android_use.capture.ProjectionService::class.java)
                        .putExtra("epoch", epoch).putExtra("consent", data))
                    ready()
                } catch (_: Exception) {
                    runtime.stopIfCurrent(epoch, null)
                    reply.error("capture_failed", null, null)
                }
            }, features, apps, idle, minutes)
        }
        check(onProjection == null)
        if (!projection) return start(null)
        val manager = getSystemService(android.media.projection.MediaProjectionManager::class.java)
        onProjection = ::start
        try {
            startActivityForResult(manager.createScreenCaptureIntent(), screenRequest)
        } catch (e: Exception) {
            onProjection = null
            throw e
        }
    }

    private var launchPicker: Pair<Long, Map<String, com.coredoit.coredoit_android_use.session.AppCatalog.Target>>? = null
    private var updateOffer: Pair<Long, ReleaseCheck.Offer>? = null

    private fun checkUpdate(reply: io.flutter.plugin.common.MethodChannel.Result) {
        val idle = checkNotNull(runtime.idleEpoch())
        check(!Lab.restricted && !Lab.usb)
        updateOffer = null
        Thread({
            val result = runCatching {
                ReleaseCheck.latest(BuildConfig.VERSION_CODE, BuildConfig.NETWORK_EDITION)
            }
            runOnUiThread {
                if (isDestroyed || isFinishing || !hasWindowFocus() || idle != runtime.idleEpoch() || result.isFailure) {
                    reply.error("release_unavailable", null, null)
                } else {
                    val offer = result.getOrNull()
                    updateOffer = offer?.let { idle to it }
                    reply.success(mapOf(
                        "current" to "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                        "next" to offer?.let { "${it.version} (${it.code})" },
                    ))
                }
            }
        }, "release-check").start()
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        io.flutter.plugin.common.MethodChannel(flutterEngine.dartExecutor.binaryMessenger,
            "coredoit/local").setMethodCallHandler { call, reply ->
            try {
                check((call.method in setOf("features", "recent", "recentLaunch", "lastSettings", "sessionInfo", "trustedComputers", "linkInfo", "notificationsEnabled", "appIcon") || hasWindowFocus()) && !isFinishing)
                when (call.method) {
                    // Publishing with full control is a separate, explicit request; never part of saved settings.
                    "publishControl" -> runtime.connectNetwork({ result ->
                        result.fold({ reply.success(null) }, { reply.error("failed", null, null) })
                    }, funnel = true, control = true)
                    "recentLaunch" -> {
                        val idle = checkNotNull(runtime.idleEpoch())
                        runtime.launchChoices(savedOnly = true) { choices ->
                            // Display only. Never arm the picker or start a connection here.
                            reply.success(if (runtime.idleEpoch() != idle) null else
                                choices.associate { it.first.name to it.first.label })
                        }
                    }
                    "launchChoices" -> {
                        val idle = checkNotNull(runtime.idleEpoch())
                        runtime.launchChoices { choices ->
                            if (runtime.idleEpoch() != idle || !hasWindowFocus()) {
                                reply.error("changed", null, null)
                            } else {
                                launchPicker = idle to choices.associate { it.first.name to it.first }
                                reply.success(choices.map { (app, remembered) ->
                                    mapOf("package" to app.name, "label" to app.label, "selected" to remembered)
                                })
                            }
                        }
                    }
                    "waitLaunch" -> {
                        val (idle, choices) = checkNotNull(launchPicker)
                        launchPicker = null
                        val apps = call.argument<List<String>>("apps")!!.map { choices.getValue(it) }
                        runtime.waitLaunch(apps, idle) { result ->
                            result.fold({ reply.success(null) }, { reply.error("failed", null, null) })
                        }
                    }
                    "checkUpdate" -> checkUpdate(reply)
                    "downloadUpdate" -> {
                        val (idle, offer) = checkNotNull(updateOffer)
                        updateOffer = null
                        check(idle == runtime.idleEpoch())
                        openBrowser(offer.url)
                        reply.success(null)
                    }
                    "features" -> reply.success(runtime.localOptions())
                    "pause" -> {
                        runtime.pause(call.arguments as Boolean)
                        reply.success(null)
                    }
                    "recent" -> runtime.recent { reply.success(it) }
                    "appIcon" -> runtime.appIcon(call.argument<String>("package")!!) { reply.success(it) }
                    "lastSettings" -> runtime.lastSettings { reply.success(it) }
                    "sessionInfo" -> reply.success(runtime.sessionInfo())
                    "trustedComputers" -> runtime.trustedComputers { result ->
                        result.fold({ reply.success(it) }, { reply.error("unavailable", null, null) })
                    }
                    "linkInfo" -> runtime.linkInfo { result ->
                        result.fold({ reply.success(it) }, { reply.error("unavailable", null, null) })
                    }
                    // The number stays in this dialog. Only the name of the computer comes back.
                    "pairComputer" -> {
                        check(pairing == null && runtime.idleEpoch() != null && !runtime.previousWay)
                        pairing = PairPanel(this) { name ->
                            pairing = null
                            reply.success(name)
                        }.also(PairPanel::show)
                    }
                    "setPreviousWay" -> runtime.setPreviousWay(call.arguments as Boolean) { result ->
                        result.fold({ reply.success(null) }, { reply.error("failed", null, null) })
                    }
                    "setOutside" -> runtime.setOutside(call.arguments as Boolean) { result ->
                        result.fold({ reply.success(null) }, { reply.error("failed", null, null) })
                    }
                    "loginOutside" -> runtime.loginOutside { result ->
                        result.fold({ reply.success(null) }, { reply.error("failed", null, null) })
                    }
                    "openOutsideLogin" -> {
                        openBrowser(runtime.outsideLogin())
                        reply.success(null)
                    }
                    "forgetOutside" -> runtime.forgetOutside { result ->
                        result.fold({ reply.success(null) }, { reply.error("failed", null, null) })
                    }
                    "forgetLinked" -> runtime.forgetLinked(call.argument<String>("id")) { result ->
                        result.fold({ reply.success(null) }, { reply.error("failed", null, null) })
                    }
                    "forgetComputer" -> runtime.forgetComputer(call.argument<String>("id")!!) { result ->
                        result.fold({ reply.success(null) }, { reply.error("failed", null, null) })
                    }
                    "notificationsEnabled" -> reply.success(
                        getSystemService(android.app.NotificationManager::class.java)?.areNotificationsEnabled() == true)
                    "openNotificationSettings" -> {
                        startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName))
                        reply.success(null)
                    }
                    "remember" -> {
                        runtime.remember(call.argument<String>("target"))
                        reply.success(null)
                    }
                    "openSelected" -> {
                        runtime.openSelected(this, call.argument<String>("target")!!)
                        reply.success(null)
                    }
                    "revokePrivate" -> {
                        runtime.revokePrivate()
                        reply.success(null)
                    }
                    "waitPrivate" -> {
                        val idle = checkNotNull(runtime.idleEpoch())
                        runtime.waitPrivate(call.argument<String>("target")!!,
                            call.argument<Boolean>("control")!!, idle,
                            minutes = call.argument<Int>("minutes") ?: 30,
                            scroll = call.argument<Boolean>("scroll") == true) { result ->
                            result.fold({ reply.success(null) }, { reply.error("failed", null, null) })
                        }
                    }
                    "start" -> {
                        check(!runtime.status(false).active)
                        val features = call.argument<List<String>>("features")!!.map(Feature::valueOf).toSet()
                        startOptions(call.argument<String>("target")!!, call.argument<Boolean>("control")!!,
                            features, call.argument<List<String>>("apps")!!.toSet(), call.argument<Boolean>("private") == true,
                            call.argument<Int>("minutes") ?: SessionManager.DEFAULT_MINUTES, reply)
                    }
                    "run" -> {
                        runtime.runLocal(Feature.valueOf(call.argument<String>("feature")!!),
                            call.argument<Int>("count")!!, call.argument<String>("goal")!!,
                            call.argument<String>("target")!!)
                        reply.success(null)
                    }
                    "cancel" -> { Reminders.cancel(this); reply.success(null) }
                    "schedule" -> {
                        if (android.os.Build.VERSION.SDK_INT >= 33 &&
                            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != 0) {
                            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 904)
                            reply.error("permission", null, null)
                        } else {
                            check(getSystemService(android.app.NotificationManager::class.java)!!.areNotificationsEnabled())
                            Reminders.schedule(this, call.argument<String>("name")!!, call.argument<Int>("hour")!!,
                                call.argument<Int>("minute")!!, call.argument<List<Int>>("days")!!.toSet())
                            reply.success(null)
                        }
                    }
                    else -> reply.notImplemented()
                }
            } catch (_: Exception) { reply.error("failed", null, null) }
        }
        io.flutter.plugin.common.MethodChannel(flutterEngine.dartExecutor.binaryMessenger,
            "coredoit/inventory").setMethodCallHandler { call, reply ->
            if (call.method == "review") review(call.arguments as? String ?: "", reply)
            else reply.notImplemented()
        }
        // Setting up, waiting for a number and reading a result all happen here with hands off the screen.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        ControlApi.setUp(flutterEngine.dartExecutor.binaryMessenger, this)
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        onProjection = null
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
    override fun approvePairing(id: String, callback: (Result<Unit>) -> Unit) {
        val name = runtime.pendingControl(id) ?: return runtime.approvePairing(id, callback = callback)
        // The strongest permission gets its own native warning, on top of the button in the app.
        val box = android.app.AlertDialog.Builder(this, CoredoitStyle.THEME)
            .setTitle("확인 없는 앱 조작을 허용할까요?")
            .setMessage("$name\n\n인터넷으로 연결된 이 서비스의 AI가 선택한 앱에서 클릭·입력·좌표 동작을 바로 실행하고 화면 이미지를 받습니다. " +
                "동작마다 다시 묻지 않습니다. 메시지 전송·구매·삭제가 실제로 일어날 수 있습니다.\n\n" +
                "직접 시작한 연결일 때만 허용하세요. 이번 세션에서만 유효하고 최대 10분 뒤 끝납니다. 세션 중지를 누르면 바로 끊깁니다.")
            .setNegativeButton("거부") { _, _ ->
                // Reported as a refusal, so the app never says "approved" after this button.
                runtime.denyPairing(id) { callback(Result.failure(FlutterError("denied", "Not approved", null))) }
            }
            .setPositiveButton("확인 없이 조작 허용") { _, _ -> runtime.approvePairing(id, acceptControl = true, callback = callback) }
            .setOnCancelListener { callback(Result.failure(IllegalStateException("Not approved"))) }
            .create()
        box.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        box.show()
        CoredoitStyle.apply(box)
        box.getButton(android.app.AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
    }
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

    override fun stopSession(callback: (Result<ControlStatus>) -> Unit) = runtime.stop(callback = callback)
}
