package com.coredoit.coredoit_android_use

import com.coredoit.coredoit_android_use.integration.LocalFeatures
import com.coredoit.coredoit_android_use.advanced.Feature
import com.coredoit.coredoit_android_use.advanced.Grant
import com.coredoit.coredoit_android_use.session.ActivityLog
import android.app.Application
import com.coredoit.coredoit_android_use.capture.ProjectionService
import com.coredoit.coredoit_android_use.session.PrivateWindow
import com.coredoit.coredoit_android_use.oauth.Provider
import com.coredoit.coredoit_android_use.oauth.StaticClient
import com.coredoit.coredoit_android_use.engine.ActionConsent
import com.coredoit.coredoit_android_use.oauth.OAuthService
import com.coredoit.coredoit_android_use.network.Tailnet
import com.coredoit.coredoit_android_use.session.BridgeProof
import java.io.File
import com.coredoit.coredoit_android_use.bridge.AppEntry
import com.coredoit.coredoit_android_use.session.AppCatalog
import com.coredoit.coredoit_android_use.session.PlatformCommands
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.coredoit.coredoit_android_use.access.ControlService
import com.coredoit.coredoit_android_use.bridge.ControlStatus
import com.coredoit.coredoit_android_use.mcp.LocalMcpServer
import com.coredoit.coredoit_android_use.mcp.LaunchSession
import com.coredoit.coredoit_android_use.access.AndroidScreenPort
import com.coredoit.coredoit_android_use.access.PasteRule
import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.session.SessionManager
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class ControlApplication : Application() {
    @Volatile private var local: LocalFeatures? = null
    @Volatile private var activityLog = ActivityLog()
    private val tailnet by lazy {
        Tailnet(File(applicationInfo.nativeLibraryDir, "libcoredoit_tsnet.so"),
            File(noBackupFilesDir, "tailnet"))
    }
    @Volatile private var publicMode = false
    @Volatile private var restrictedActions = false
    @Volatile private var oauth: OAuthService? = null
    private val optionalClients by lazy {
        buildList {
            if (BuildConfig.GEMINI_ID.isNotEmpty())
                add(StaticClient(Provider.GEMINI, BuildConfig.GEMINI_ID, BuildConfig.GEMINI_REDIRECT))
            if (BuildConfig.GROK_ID.isNotEmpty())
                add(StaticClient(Provider.GROK, BuildConfig.GROK_ID, BuildConfig.GROK_REDIRECT))
        }
    }
    private val actionWorker = Executors.newSingleThreadExecutor()
    @Volatile private var currentEngine: ControlEngine? = null
    private val actions: ActionConsent = ActionConsent(SystemClock::elapsedRealtime,
        restrict = Lab.policy,
        onRequest = { item ->
            main.post { presentAction(item) }
        }) {
        if (publicMode) currentOAuth()?.takeIf { it.canRequest() }?.accessId()
        else if (session.active && local?.has(Feature.BROWSE) == true) "guided:" + epoch.get() else null
    }
    private fun presentAction(item: ActionConsent.Request) {
        if (actions.pending() !== item) return
        val valid = { actions.pending() === item }
        val decide: (Boolean) -> Unit = { approve ->
            if (approve) approveAction(item.id) {} else denyAction(item.id) {}
        }
        if (restrictedActions) Lab.present(item, valid, decide)
        else ActionPrompt.show(item, valid, decide)
    }

    internal fun imageActive(id: Long) = id == epoch.get() && session.active &&
        local?.has(Feature.IMAGE) == true && ControlService.ready()

    internal fun scopeSummary(control: Boolean) = buildString {
        append(if (control) "화면 읽기 및 제어" else "화면 읽기")
        val ext = local ?: return@buildString
        if (ext.has(Feature.BROWSE)) append(" · 스크롤 허용, 클릭·입력·실행은 매번 확인")
        if (ext.has(Feature.TEXT)) append(" · 긴 글 및 영역 읽기, 스크롤 권한 시 연속 수집")
        if (ext.has(Feature.IMAGE)) append(" · 화면 이미지 건별 확인")
        if (ext.has(Feature.IMAGE) && ext.has(Feature.BROWSE)) append(" · 사설 연결에서 표시된 위치 동작은 건별 확인")
        if (ext.has(Feature.SWITCH)) append("\n전환 범위: " + ext.packages.joinToString())
    }

    private val pairingLock = Any()

    private fun currentOAuth(): OAuthService? = synchronized(pairingLock) {
        val view = tailnet.view
        val url = view.url ?: return null
        if (!publicMode || !session.active || session.control || !tailnet.running) return null
        val id = epoch.get()
        oauth ?: OAuthService(url.removeSuffix("/mcp"), optionalClients, restrictedClient = Lab.restricted,
            restrictedActions = restrictedActions) {
            id == epoch.get() && publicMode && tailnet.view === view && tailnet.running &&
                session.active && !session.control && ControlService.ready()
        }.also { service ->
            if (BuildConfig.DEBUG && Lab.restricted) {
                service.observe = { event -> android.util.Log.i("CoredoitOAuth", event.name) }
            }
            oauth = service
        }
    }

    private val inventory = com.coredoit.coredoit_android_use.session.InventoryGrant(SystemClock::elapsedRealtime)

    fun inventoryOwner(name: String): String? {
        if (Lab.restricted) return null
        val auth = currentOAuth() ?: return null
        val owner = auth.accessId() ?: return null
        return owner.takeIf { auth.clientName() == name && auth.accessId() == owner }
    }

    fun shareOnce(name: String, owner: String, apps: List<AppEntry>): Boolean {
        if (inventoryOwner(name) != owner || !ControlService.ready()) return false
        inventory.allow(owner, apps)
        return true
    }

    @Volatile private var wireless: Pair<Tailnet.View, String>? = null

    private fun approvePrivate(number: String): String? {
        val view = tailnet.view
        if (publicMode || view.state != "connected" || !tailnet.running) return null
        val id = epoch.get()
        val scope = local
        val initial = wireless
        val bytes = ByteArray(16).also(java.security.SecureRandom()::nextBytes)
        val credential = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val recipient = view to credential
        fun live(token: String) = epoch.get() == id && session.token == token &&
            !publicMode && tailnet.view === view && tailnet.running && local === scope && ControlService.ready()
        fun rotate() {
            if (scope?.has(Feature.BROWSE) == true) actions.enable(false)
            scope?.discardImage()
            wireless = recipient
        }
        // Only the focused, numbered private prompt may open the user's selected app.
        // Rotate the old recipient before showing the target; never pass a package from MCP.
        // Full control (autonomous mode) may open any of its apps anyway, so it opens the
        // selected one here too; other sessions keep the single-app, browse-or-image limit.
        val openTarget: ((MainActivity, String) -> Boolean)? =
            if (scope == null || Lab.restricted || Lab.usb || (!session.control && (scope.packages.size != 1 ||
                !(scope.has(Feature.BROWSE) || scope.has(Feature.IMAGE))))) null
            else { activity, token ->
                runCatching {
                    scope.serial {
                        val pinned = checkNotNull(scope.pinned(scope.active))
                        check(pinned.name == session.target && catalog.resolve(pinned.name) == pinned &&
                            live(token) && wireless === initial &&
                            UsbApprovalProvider.foreground === activity && !activity.isFinishing &&
                            !activity.isDestroyed && UsbApprovalProvider.dialog?.window?.decorView?.hasWindowFocus() == true)
                        rotate()
                        activity.startActivity(android.content.Intent.makeMainActivity(pinned.component))
                    }
                    live(token)
                }.getOrDefault(false)
            }
        val approved = UsbApprovalProvider.prompt(number, openTarget = openTarget).getString("grant")
        if (approved == null || !live(approved) ||
            wireless !== (if (openTarget == null) initial else recipient)) {
            if (wireless === recipient) stopIfCurrent(id)
            return null
        }
        if (openTarget == null) rotate()
        if (scope?.has(Feature.BROWSE) == true && session.active) actions.enable(true)
        return credential
    }

    private fun privateAccess(header: String?): Boolean {
        val (view, credential) = wireless ?: return false
        return header != null && tailnet.running && view === tailnet.view &&
            java.security.MessageDigest.isEqual(header.toByteArray(), "Bearer $credential".toByteArray())
    }

    private fun closeNetwork() {
        wireless = null
        local?.discardImage()
        inventory.clear()
        actions.enable(false)
        val old = synchronized(pairingLock) {
            publicMode = false
            restrictedActions = false
            oauth.also { oauth = null }
        }
        old?.close()
        tailnet.stop()
    }

    @Volatile private var standby: PrivateWindow? = null
    @Volatile private var privateGroup: LocalFeatures? = null
    private var proof: BridgeProof? = null
    private val catalog by lazy { AppCatalog(this) }
    @Volatile private var selected: AppCatalog.Target? = null
    private val session = SessionManager({ it == selected?.name }, SystemClock::elapsedRealtime)
    private val catalogWorker = Executors.newSingleThreadExecutor()

    // Optional shortcut is an identity hint only; never persist grants, input, or bearer tokens.
    private val shortcut by lazy { File(noBackupFilesDir, "recent-app") }
    internal fun remember(name: String?) {
        if (name == null) {
            shortcut.delete()
            return
        }
        val app = catalog.resolve(name)
        check(catalog.valid(app))
        shortcut.writeText(listOf(app.name, app.uid, app.updated).joinToString(":"))
    }

    // "Last settings": app identities and option choices only. Never grants, pairing, input or tokens;
    // a changed or protected app hides the whole entry instead of substituting another app.
    private val lastSettingsFile by lazy { File(noBackupFilesDir, "last-settings") }

    internal fun saveLastSettings(target: String, control: Boolean, features: Set<Feature>, apps: Set<String>, private: Boolean) {
        catalogWorker.execute {
            runCatching {
                val ids = (listOf(target) + apps.sorted()).map { name ->
                    catalog.resolve(name).let { listOf(it.name, it.uid, it.updated).joinToString(":") }
                }
                lastSettingsFile.writeText(org.json.JSONObject()
                    .put("apps", org.json.JSONArray(ids)).put("control", control)
                    .put("features", org.json.JSONArray(features.map { it.name }.sorted()))
                    .put("private", private).toString())
            }
        }
    }

    internal fun lastSettings(callback: (Map<String, Any>?) -> Unit) {
        catalogWorker.execute {
            val value = runCatching {
                val json = org.json.JSONObject(lastSettingsFile.readText())
                val ids = json.getJSONArray("apps").let { list -> List(list.length()) { list.getString(it) } }
                val names = ids.map { hint ->
                    val app = catalog.resolve(hint.substringBefore(':'))
                    check(listOf(app.name, app.uid, app.updated).joinToString(":") == hint)
                    app.name
                }
                val features = json.getJSONArray("features").let { list -> List(list.length()) { list.getString(it) } }
                features.forEach { Feature.valueOf(it) }
                mapOf("target" to names.first(), "apps" to names.drop(1), "features" to features,
                    "control" to json.getBoolean("control"), "private" to json.getBoolean("private"))
            }.getOrNull()
            main.post { callback(value) }
        }
    }

    internal fun recent(callback: (String?) -> Unit) {
        catalogWorker.execute {
            val name = runCatching {
                val hint = shortcut.readText()
                val app = catalog.resolve(hint.substringBefore(':'))
                app.name.takeIf { listOf(app.name, app.uid, app.updated).joinToString(":") == hint }
            }.getOrNull()
            main.post { callback(name) }
        }
    }

    internal fun openSelected(activity: MainActivity, name: String) {
        check(UsbApprovalProvider.foreground === activity && activity.hasWindowFocus())
        val state = status(false)
        check(state.active && state.target == name && ControlService.ready())
        val target = checkNotNull(local?.pinned(name) ?: selected)
        check(target.name == name && catalog.valid(target) && status(false).active)
        activity.startActivity(android.content.Intent.makeMainActivity(target.component))
    }

    fun listApps(callback: (Result<List<AppEntry>>) -> Unit) {
        catalogWorker.execute {
            val result = runCatching { catalog.list() }
            main.post { callback(result) }
        }
    }

    fun setProtected(name: String, protect: Boolean, callback: (Result<Unit>) -> Unit) {
        worker.execute {
            val result = runCatching {
                check(!session.active && standby == null)
                catalog.protect(name, protect)
                if (protect && shortcut.isFile && shortcut.readText().substringBefore(':') == name) shortcut.delete()
            }
            main.post { callback(result) }
        }
    }
    @Volatile private var server: LocalMcpServer? = null
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val epoch = AtomicLong()

    override fun onCreate() {
        super.onCreate()
        ControlService.onRevoked = { stop() }
    }

    fun status(reveal: Boolean): ControlStatus {
        val active = server?.running == true && session.active && ControlService.ready()
        val network = tailnet.view
        standby?.let { window ->
            val granted = window.current() != null && ControlService.ready() && tailnet.running
            return ControlStatus(connected = ControlService.connected, active = granted,
                control = granted && window.control, target = privateGroup?.active ?: window.target, events = activityLog.recent(),
                networkState = (when {
                    window.launchOnly -> "standby_launch_"
                    window.workflow -> "standby_group_"
                    window.scroll && window.repeatAllowed() -> "standby_scrollreader_"
                    window.scroll -> "standby_scroll_"
                    window.repeatAllowed() -> "standby_reader_"
                    else -> "standby_"
                }) + network.state, funnel = false, remoteActions = false)
        }
        val auth = if (active) currentOAuth() else null
        val pending = auth?.pending()
        val item = if (active) actions.pending() else null
        return ControlStatus(ControlService.connected, active, active && session.control,
            if (active && reveal) session.token else null, if (active) local?.active ?: session.target else null, activityLog.recent(),
            network.state, if (active) network.url else null, publicMode, pending?.id, pending?.name,
            active && actions.enabled(), item?.id, item?.summary,
            if (active && publicMode) tailnet.dnsState else null,
            tailnet.setupState, auth?.clientName(), auth?.canRequest() == true)
    }

    /** For the session screen only: time left and whether an AI connection has been approved. */
    fun sessionInfo(): Map<String, Any> {
        standby?.let { window ->
            return mapOf("remainingMs" to window.remainingMs(), "aiConnected" to (window.current() != null))
        }
        val active = server?.running == true && session.active && ControlService.ready()
        if (!active) return emptyMap()
        return mapOf("remainingMs" to session.remainingMs(),
            "aiConnected" to (wireless != null || currentOAuth()?.clientName() != null))
    }

    fun checkSetup(callback: (Result<Unit>) -> Unit) =
        networkAction(callback) { tailnet.checkSetup(BridgeProof().encodedKey()) }

    fun setupUrl() = tailnet.setupUrl()

    fun loginUrl(): String {
        check(status(false).active || standby?.open() == true)
        return tailnet.loginUrl()
    }

    private fun <T> networkAction(callback: (Result<T>) -> Unit, action: () -> T) {
        worker.execute {
            val result = runCatching(action)
            main.post { callback(result) }
        }
    }

    fun connectNetwork(callback: (Result<Unit>) -> Unit, funnel: Boolean = false,
                       expectedEpoch: Long? = null, search: Boolean = false) {
        val id = expectedEpoch ?: epoch.get()
        networkAction(callback) {
            check(standby == null && id == epoch.get() && status(false).active && tailnet.view.state == "idle")
            check(selected?.let(catalog::valid) == true)
            val ext = local
            if (ext != null) {
                check(!Lab.restricted && ext.networkEligible(funnel))
                if (funnel) actions.enable(false)
            }
            check(!funnel || (!session.control && ext?.has(Feature.SWITCH) != true))
            if (funnel && Lab.restricted) check(session.target == Lab.target)
            check(!search || (BuildConfig.DEBUG && Lab.restricted &&
                funnel && expectedEpoch != null && session.target == Lab.target))
            restrictedActions = search
            publicMode = funnel
            try {
                tailnet.start(checkNotNull(proof).encodedKey(), funnel)
                check(id == epoch.get() && session.active)
            } catch (failure: Exception) {
                closeNetwork()
                throw failure
            }
        }
    }

    fun disconnectNetwork(callback: (Result<Unit>) -> Unit) =
        networkAction(callback) {
            check(standby == null)
            if (wireless != null && !publicMode && !Lab.restricted && !Lab.usb) {
                epoch.incrementAndGet()
                session.stop()
                actions.enable(false)
                closeServer()
            } else {
                closeNetwork()
                if (session.active && local?.has(Feature.BROWSE) == true) actions.enable(true)
            }
        }

    fun issueCode(callback: (Result<String>) -> Unit) =
        networkAction(callback) {
            actions.enable(false)
            checkNotNull(currentOAuth()).issueCode()
        }

    fun revokeClient(callback: (Result<Unit>) -> Unit) =
        networkAction(callback) {
            actions.enable(false)
            checkNotNull(currentOAuth()).revokeClient()
        }

    fun setRemoteActions(enabled: Boolean, callback: (Result<Unit>) -> Unit) =
        networkAction(callback) { actions.enable(enabled) }

    fun denyAction(id: String, callback: (Result<Unit>) -> Unit) =
        networkAction(callback) {
            val command = checkNotNull(actions.pending()).command
            actions.decide(id, false)
            activityLog.record(command.action, ActivityLog.Result.DENIED)
        }

    fun approveAction(id: String, callback: (Result<Unit>) -> Unit) =
        networkAction(callback) {
            val scope = local
            val engine = checkNotNull(scope?.engine ?: currentEngine)
            val log = activityLog
            val item = checkNotNull(actions.decide(id, true))
            actionWorker.execute {
                val result = try {
                    if (scope == null) engine.deliver(item)
                    else scope.serial {
                        if (scope.engine !== engine) com.coredoit.coredoit_android_use.engine.contract.Outcome("not_sent", "stale_snapshot")
                        else engine.deliver(item)
                    }
                } catch (_: Exception) {
                    com.coredoit.coredoit_android_use.engine.contract.Outcome("unknown", "interrupted")
                }
                if (BuildConfig.DEBUG && Lab.restricted &&
                    item.command.action in setOf("type", "click")) {
                    val stage = if (result.outcome == "sent") "SENT" else "NOT_CONFIRMED"
                    android.util.Log.i("CoredoitRead", "${item.command.action}_$stage")
                }
                // Also release an approval if the scope was busy before deliver() ran.
                actions.finish(item, result)
                log.record(item.command.action, when (result.outcome) {
                    "sent" -> ActivityLog.Result.OK
                    "not_sent" -> ActivityLog.Result.DENIED
                    else -> ActivityLog.Result.FAILED
                })
            }
        }

    fun approvePairing(id: String, callback: (Result<Unit>) -> Unit) =
        networkAction(callback) { check(currentOAuth()?.approve(id) == true) }

    fun denyPairing(id: String, callback: (Result<Unit>) -> Unit) =
        networkAction(callback) { checkNotNull(currentOAuth()).deny(id); Unit }

    fun forgetNetwork(callback: (Result<Unit>) -> Unit) =
        networkAction(callback) {
            check(!session.active && tailnet.view.state == "idle")
            tailnet.forget()
        }

    // Only the single session worker creates and closes the transport.
    private fun closeServer() {
        standby?.let {
            it.close()
            standby = null
            privateGroup = null
            StandbyPrompt.cancel()
            ControlService.bindPort(null)
        }
        local?.discardImage()
        if (local?.has(Feature.IMAGE) == true && android.os.Build.VERSION.SDK_INT < 34)
            stopService(android.content.Intent(this, ProjectionService::class.java))
        local = null
        currentEngine = null
        proof = null
        closeNetwork()
        selected = null
        ControlService.bindPort(null)
        server?.stop()
        server = null
    }

    // A USB preparation is not a grant. A local start, stop or revocation invalidates it.
    internal fun idleEpoch(): Long? {
        val id = epoch.get()
        return id.takeIf { !session.active && server == null && !publicMode && epoch.get() == id }
    }

    // Invalidate the epoch immediately; allow the final JSON-RPC response to flush
    // before tearing down its HTTPS transport. Never let delayed cleanup hit a new grant.
    private fun finishBatch(id: Long): Boolean {
        if (!epoch.compareAndSet(id, id + 1)) return false
        session.stop()
        actions.enable(false)
        local?.discardImage()
        if (local?.has(Feature.IMAGE) == true && android.os.Build.VERSION.SDK_INT < 34)
            stopService(android.content.Intent(this, ProjectionService::class.java))
        worker.schedule({
            if (epoch.get() == id + 1) closeServer()
        }, 750, TimeUnit.MILLISECONDS)
        return true
    }

    internal fun stopIfCurrent(id: Long): Boolean {
        if (!epoch.compareAndSet(id, id + 1)) return false
        closeSession(null)
        return true
    }

    internal fun preparedGrant(id: Long, control: Boolean): String? {
        val state = status(true)
        return state.token?.takeIf { epoch.get() == id && state.target == Lab.target &&
            state.control == control && state.funnel != true && local == null }
    }

    internal fun launchPreparedTarget(activity: MainActivity, id: Long) {
        val pinned = selected ?: return
        if (pinned.name == Lab.target && catalog.valid(pinned) &&
            preparedGrant(id, false) != null && UsbApprovalProvider.foreground === activity) {
            activity.startActivity(android.content.Intent.makeMainActivity(pinned.component))
        }
    }

    // Bind the local confirmation to this exact read-only session AND issuer lifetime.
    internal fun preparedAuth(id: Long): OAuthService? {
        if (!BuildConfig.DEBUG || !Lab.restricted || epoch.get() != id ||
            session.target != Lab.target || local != null || session.control ||
            !ControlService.ready()) return null
        return currentOAuth()?.takeIf { epoch.get() == id }
    }

    internal fun openPairedTarget(activity: MainActivity, id: Long, auth: OAuthService) {
        val target = checkNotNull(selected)
        check(target.name == Lab.target && catalog.valid(target))
        check(UsbApprovalProvider.foreground === activity && preparedAuth(id) === auth &&
            auth.clientName() == "ChatGPT" && (!auth.canRequest() || restrictedActions))
        if (auth.canRequest()) actions.enable(true)
        activity.startActivity(android.content.Intent.makeMainActivity(target.component))
    }

    // Explicit local approval can replace only the exact private window shown in the dialog.
    internal fun privatePreparation(): Pair<Long, String?>? {
        val id = epoch.get()
        val target = standby?.target
        if (target == null && idleEpoch() != id) return null
        return if (epoch.get() == id && !publicMode) id to target else null
    }

    internal fun prepareApprovedApp(activity: MainActivity, expected: Pair<Long, String?>,
                                    target: String, paste: PasteRule?, workflow: Boolean, callback: (Result<Unit>) -> Unit) {
        check(BuildConfig.DEBUG && Lab.restricted)
        fun startWaiting(id: Long) {
            if (UsbApprovalProvider.foreground !== activity || idleEpoch() != id) {
                callback(Result.failure(IllegalStateException("Preparation changed")))
                return
            }
            waitPrivate(target, true, id, paste, workflow, callback = callback)
        }
        if (expected != privatePreparation()) {
            callback(Result.failure(IllegalStateException("Session changed")))
        } else if (expected.second == null) {
            startWaiting(expected.first)
        } else if (epoch.compareAndSet(expected.first, expected.first + 1)) {
            closeSession { result ->
                result.fold({ startWaiting(expected.first + 1) }, { callback(Result.failure(it)) })
            }
        } else callback(Result.failure(IllegalStateException("Session changed")))
    }

    internal fun revokePrivate() {
        checkNotNull(standby).revoke()
        StandbyPrompt.cancel()
    }

    // Private waiting is deliberately separate from ordinary sessions and OAuth.
    internal fun waitPrivate(target: String, control: Boolean, idle: Long, paste: PasteRule? = null, workflow: Boolean = false,
                             minutes: Int = if (workflow) 10 else 30, scroll: Boolean = false,
                             callback: (Result<Unit>) -> Unit) {
        if (idleEpoch() != idle || !epoch.compareAndSet(idle, idle + 1)) {
            callback(Result.failure(IllegalStateException("Session changed")))
            return
        }
        val id = idle + 1
        networkAction(callback) {
            check(epoch.get() == id && server == null && tailnet.view.state == "idle" &&
                ControlService.ready() && !publicMode && !session.active)
            val app = catalog.resolve(target)
            check(paste == null || (BuildConfig.DEBUG && Lab.restricted &&
                control && target == paste.target))
            val group = if (!workflow) emptyMap() else {
                check(BuildConfig.DEBUG && Lab.restricted && control &&
                    paste == null && target == Lab.group.first())
                Lab.group.associateWith(catalog::resolve)
            }
            if (scroll || minutes > 30) check(!control && !workflow && !Lab.usb && !Lab.restricted)
            val window = PrivateWindow(target, control, workflow, minutes, scroll, clock = SystemClock::elapsedRealtime)
            val port = AndroidScreenPort(target).also { it.pasteScope = paste }
            val log = ActivityLog()
            fun valid() = epoch.get() == id && standby === window && window.open() &&
                ControlService.ready() && !publicMode && tailnet.running &&
                tailnet.view.state == "connected" && catalog.valid(app)
            val key = BridgeProof { valid() }
            var bound: Pair<Long, LocalFeatures>? = null
            fun scopedFeatures(): LocalFeatures = synchronized(window) {
                val generation = checkNotNull(window.current())
                bound?.takeIf { it.first == generation }?.let { return@synchronized it.second }
                val live = { window.current() == generation && valid() }
                check(live())
                val grant = Grant(group.keys, setOf(Feature.SWITCH), SystemClock.elapsedRealtime() + 600_000)
                val extension = LocalFeatures(grant, group, target, live, catalog::valid, bind = { next ->
                    val scopedPort = AndroidScreenPort(next.name)
                    val ok = { live() && catalog.valid(next) }
                    check(ok())
                    ControlService.bindPort(scopedPort)
                    ControlEngine(scopedPort, ok, ok, next.name, next.label, PlatformCommands(next, ok))
                }, revoke = {
                    synchronized(window) { if (window.current() == generation) window.revoke() }
                })
                privateGroup = extension
                bound = generation to extension
                extension
            }
            val next = LocalMcpServer(null, log, key, pair = { number ->
                val revision = window.revision()
                var ticket = revision
                val openTarget: ((MainActivity) -> Boolean)? =
                    if (control || workflow || Lab.restricted || Lab.usb) null else { activity ->
                        val prepared = window.prepareOpen(revision) {
                            check(valid() && UsbApprovalProvider.foreground === activity &&
                                !activity.isFinishing && !activity.isDestroyed &&
                                UsbApprovalProvider.dialog?.window?.decorView?.hasWindowFocus() == true)
                            activity.startActivity(android.content.Intent.makeMainActivity(app.component))
                        }
                        if (prepared != null) ticket = prepared
                        prepared != null
                    }
                val approval = if (valid()) StandbyPrompt.ask(this, window, number,
                    if (workflow) Lab.groupLabel else app.label, paste != null, ::valid, openTarget) else null
                if (approval != null && valid()) window.approve(ticket, approval == "repeat_read") else null
            }, batchCloser = {
                if (workflow || Lab.restricted || Lab.usb) null else window.current()?.let { generation ->
                    { valid() && window.endBatch(generation) && finishBatch(id) }
                }
            }, beginRead = { header -> valid() && window.beginRead(header) }, sessionFeatures = if (workflow) ::scopedFeatures else null, sessionEngine = {
                // A new grant never reactivates old MCP sessions or snapshot references.
                val generation = window.current()
                val read = { generation != null && valid() && window.current() == generation }
                val write = { control && read() }
                ControlEngine(port, read, write, target, app.label, PlatformCommands(app, write),
                    taskRemaining = window::remainingMs, repeatRead = window::repeatAllowed,
                    standbyRemaining = window::standbyMs, scrollOnly = window.scroll)
            })
            startStandby(id, window, log, port, next, key, ::valid)
        }
    }

    private fun startStandby(id: Long, window: PrivateWindow, log: ActivityLog, port: AndroidScreenPort?,
                             next: LocalMcpServer, key: BridgeProof, valid: () -> Boolean) {
        try {
            standby = window
            activityLog = log
            ControlService.bindPort(port)
            next.start { header -> valid() && window.authorize(header) }
            server = next
            check(epoch.get() == id && ControlService.ready())
            tailnet.start(key.encodedKey(), false)
            worker.schedule({ stopIfCurrent(id) }, window.minutes.toLong(), TimeUnit.MINUTES)
            check(epoch.get() == id && ControlService.ready())
        } catch (e: Exception) {
            closeServer()
            throw e
        }
    }

    internal fun launchChoices(savedOnly: Boolean = false, callback: (List<Pair<AppCatalog.Target, Boolean>>) -> Unit) {
        check(BuildConfig.NETWORK_EDITION && !Lab.restricted && !Lab.usb && idleEpoch() != null)
        catalogWorker.execute {
            val choices = runCatching { catalog.launchChoices(savedOnly).map { it to catalog.remembered(it) } }
                .getOrDefault(emptyList())
            main.post { callback(choices) }
        }
    }

    internal fun waitLaunch(targets: List<AppCatalog.Target>, idle: Long, callback: (Result<Unit>) -> Unit) {
        val byName = targets.associateBy { it.name }
        check(BuildConfig.NETWORK_EDITION && !Lab.restricted && !Lab.usb)
        require(targets.size in 1..4 && byName.size == targets.size)
        check(idleEpoch() == idle && epoch.compareAndSet(idle, idle + 1))
        val id = idle + 1
        networkAction(callback) {
            fun ready() = epoch.get() == id && !publicMode && !session.active && ControlService.ready()
            check(ready() && server == null && tailnet.view.state == "idle" && targets.all(catalog::launchValid))
            catalog.rememberLaunch(targets)
            val names = targets.joinToString("\n") { "${it.label} · ${it.name}" }
            val window = PrivateWindow(names, false, minutes = 10, launchOnly = true, clock = SystemClock::elapsedRealtime)
            val log = ActivityLog()
            fun valid() = ready() && standby === window && window.open() &&
                tailnet.running && tailnet.view.state == "connected"
            val key = BridgeProof { valid() }
            val next = LocalMcpServer(null, log, key, pair = { number ->
                val revision = window.revision()
                if (valid() && StandbyPrompt.ask(this, window, number, "앱 실행 전용", false, ::valid) == "approved"
                    && valid() && targets.all(catalog::launchValid)) window.approve(revision) else null
            }, launchSession = {
                val generation = checkNotNull(window.current())
                fun live() = valid() && window.current() == generation
                LaunchSession(byName.mapValues { it.value.label },
                    { live() && targets.all(catalog::launchValid) }, window::remainingMs,
                    { ControlService.instance?.rootInActiveWindow?.packageName?.toString() },
                    { pkg ->
                        val pinned = byName.getValue(pkg)
                        PlatformCommands(pinned) { catalog.launchValid(pinned) && live() }.open()
                    }, { live() && window.endBatch(generation) && finishBatch(id) })
            })
            startStandby(id, window, log, null, next, key, ::valid)
        }
    }

    fun start(target: String, control: Boolean, callback: (Result<ControlStatus>) -> Unit,
              features: Set<Feature> = emptySet(), extra: Set<String> = emptySet(),
              idle: Long? = null) {
        val id = if (idle == null) epoch.incrementAndGet() else {
            if (idleEpoch() != idle || !epoch.compareAndSet(idle, idle + 1)) {
                callback(Result.failure(IllegalStateException("Session changed")))
                return
            }
            idle + 1
        }
        worker.execute {
            val result = runCatching {
                session.stop()
                closeServer()
                check(id == epoch.get() && ControlService.ready())
                val app = catalog.resolve(target)
                selected = app
                session.start(target, control)
                val granted = {
                    val valid = epoch.get() == id && ControlService.ready() &&
                        session.target == target && catalog.valid(app)
                    if (!valid && epoch.compareAndSet(id, id + 1)) {
                        worker.execute {
                            if (selected === app) {
                                session.stop()
                                closeServer()
                            }
                        }
                    }
                    valid && epoch.get() == id
                }
                if (!Lab.usb && !Lab.restricted) check(features.none { it.laboratoryOnly })
                if (Feature.TEXT in features) check(!Lab.restricted && !Lab.usb)
                val guided = Feature.BROWSE in features
                if (guided) {
                    check(!control && !Lab.restricted && !Lab.usb)
                    check(features.all { it in setOf(Feature.TEXT, Feature.BROWSE, Feature.SWITCH, Feature.IMAGE) })
                } else {
                    check(control || features.none { it in setOf(Feature.SWITCH, Feature.REPEAT, Feature.AI) })
                }
                check((Feature.SWITCH in features) == extra.isNotEmpty() && target !in extra && extra.size <= 3)
                val extension = if (features.isEmpty()) null else {
                    val targets = extra.associateWith(catalog::resolve) + (target to app)
                    val grant = Grant(targets.keys, features, SystemClock.elapsedRealtime() + 600_000)
                    LocalFeatures(grant, targets, target, granted, catalog::valid, privateOnly = {
                        !publicMode && !Lab.restricted && !Lab.usb &&
                            (wireless == null || (wireless?.first === tailnet.view && tailnet.running))
                    }, audience = {
                        when {
                            publicMode -> currentOAuth()?.accessId()
                            wireless != null -> wireless
                            else -> grant
                        }
                    }, bind = { next ->
                        val port = AndroidScreenPort(next.name)
                        val read = { granted() && catalog.valid(next) }
                        val write = { read() && session.control }
                        ControlService.bindPort(port)
                        ControlEngine(port, read, write, next.name, next.label, PlatformCommands(next, write),
                            actions, taskRemaining = session::remainingMs, browse = guided,
                            approvedLaunch = { valid -> PlatformCommands(next) { read() && valid() }.open() })
                    }, revoke = {
                        if (epoch.compareAndSet(id, id + 1)) worker.execute {
                            if (selected === app) { session.stop(); closeServer() }
                        }
                    })
                }
                local = extension
                if (guided) actions.enable(true)
                val writable = { granted() && session.control }
                val port = AndroidScreenPort(target)
                if (extension == null) ControlService.bindPort(port)
                val engine = extension?.engine ?: ControlEngine(port, granted, writable, target, app.label,
                    PlatformCommands(app, writable), actions, taskRemaining = session::remainingMs,
                    approvedLaunch = { valid -> PlatformCommands(app) { granted() && valid() }.open() })
                currentEngine = engine
                activityLog = ActivityLog()
                proof = BridgeProof { tailnet.running && granted() }
                val next = LocalMcpServer(engine, activityLog, proof, local = extension, oauth = ::currentOAuth, pair = ::approvePrivate,
                    batchCloser = {
                        if (publicMode || Lab.restricted || Lab.usb) null else wireless?.let { recipient ->
                            { !publicMode && wireless === recipient && granted() && finishBatch(id) }
                        }
                    },
                    inventory = { inventory.take(currentOAuth()?.accessId()) })
                next.start { header ->
                    granted() && if (publicMode) currentOAuth()?.authorize(header) == true
                    else if (wireless != null) privateAccess(header)
                    else session.authorize(header)
                }
                server = next
                check(id == epoch.get() && ControlService.ready())
                worker.schedule({
                    if (epoch.compareAndSet(id, id + 1)) {
                        session.stop()
                        closeServer()
                    }
                }, 10, TimeUnit.MINUTES)
                status(false)
            }.onFailure {
                session.stop()
                runCatching { closeServer() }
            }
            main.post { callback(result) }
        }
    }

    fun localOptions() = local?.takeIf { session.active }?.let { ext ->
        Feature.entries.filter(ext::has).map { it.name }
    }.orEmpty()

    fun runLocal(feature: Feature, count: Int, goal: String, pkg: String) {
        val ext = checkNotNull(local)
        check(feature in setOf(Feature.AI, Feature.REPEAT) && ext.has(feature) && session.control)
        val log = activityLog
        check(pkg == ext.active)
        check(if (feature == Feature.REPEAT) count in 1..10 else goal.isNotBlank() && goal.length <= 128)
        check(ext.queue())
        actionWorker.execute {
            val ok = runCatching { ext.perform(this, feature, count, goal, pkg) }.isSuccess
            log.record(feature.name.lowercase(), if (ok) ActivityLog.Result.OK else ActivityLog.Result.FAILED)
            main.post {
                if (local === ext) android.widget.Toast.makeText(this,
                    if (ok) "기기 작업 완료" else "작업 중단 · 화면과 모델 설정을 확인하세요",
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    fun stop(callback: ((Result<ControlStatus>) -> Unit)? = null) {
        epoch.incrementAndGet()
        closeSession(callback)
    }

    private fun closeSession(callback: ((Result<ControlStatus>) -> Unit)?) {
        session.stop()
        worker.execute {
            val result = runCatching {
                session.stop()
                closeServer()
                status(false)
            }
            main.post { callback?.invoke(result) }
        }
    }
}
