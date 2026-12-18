package com.coredoit.coredoit_android_use

import com.coredoit.coredoit_android_use.integration.LocalFeatures
import com.coredoit.coredoit_android_use.advanced.Feature
import com.coredoit.coredoit_android_use.advanced.Grant
import com.coredoit.coredoit_android_use.session.ActivityLog
import android.app.Application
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
import com.coredoit.coredoit_android_use.access.AndroidScreenPort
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
    private val actions = ActionConsent(SystemClock::elapsedRealtime) {
        currentOAuth()?.takeIf { it.canRequest() }?.accessId()
    }
    private val pairingLock = Any()

    private fun currentOAuth(): OAuthService? = synchronized(pairingLock) {
        val view = tailnet.view
        val url = view.url ?: return null
        if (!publicMode || !session.active || session.control || !tailnet.running) return null
        val id = epoch.get()
        oauth ?: OAuthService(url.removeSuffix("/mcp"), optionalClients) {
            id == epoch.get() && publicMode && tailnet.view === view && tailnet.running &&
                session.active && !session.control && ControlService.ready()
        }.also { oauth = it }
    }

    private val inventory = com.coredoit.coredoit_android_use.session.InventoryGrant(SystemClock::elapsedRealtime)

    fun inventoryOwner(name: String): String? {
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
        val approved = UsbApprovalProvider.prompt(number).getString("grant") ?: return null
        if (session.token != approved || publicMode || tailnet.view !== view || !tailnet.running) return null
        val bytes = ByteArray(16).also(java.security.SecureRandom()::nextBytes)
        val credential = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        wireless = view to credential
        return credential
    }

    private fun privateAccess(header: String?): Boolean {
        val (view, credential) = wireless ?: return false
        return header != null && tailnet.running && view === tailnet.view &&
            java.security.MessageDigest.isEqual(header.toByteArray(), "Bearer $credential".toByteArray())
    }

    private fun closeNetwork() {
        wireless = null
        inventory.clear()
        actions.enable(false)
        val old = synchronized(pairingLock) {
            publicMode = false
            oauth.also { oauth = null }
        }
        old?.close()
        tailnet.stop()
    }

    private var proof: BridgeProof? = null
    private val catalog by lazy { AppCatalog(this) }
    @Volatile private var selected: AppCatalog.Target? = null
    private val session = SessionManager({ it == selected?.name }, SystemClock::elapsedRealtime)
    private val catalogWorker = Executors.newSingleThreadExecutor()

    fun listApps(callback: (Result<List<AppEntry>>) -> Unit) {
        catalogWorker.execute {
            val result = runCatching { catalog.list() }
            main.post { callback(result) }
        }
    }

    fun setProtected(name: String, protect: Boolean, callback: (Result<Unit>) -> Unit) {
        worker.execute {
            val result = runCatching {
                check(!session.active)
                catalog.protect(name, protect)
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

    fun checkSetup(callback: (Result<Unit>) -> Unit) =
        networkAction(callback) { tailnet.checkSetup(BridgeProof().encodedKey()) }

    fun setupUrl() = tailnet.setupUrl()

    fun loginUrl(): String {
        check(status(false).active)
        return tailnet.loginUrl()
    }

    private fun <T> networkAction(callback: (Result<T>) -> Unit, action: () -> T) {
        worker.execute {
            val result = runCatching(action)
            main.post { callback(result) }
        }
    }

    fun connectNetwork(callback: (Result<Unit>) -> Unit, funnel: Boolean = false) {
        val id = epoch.get()
        networkAction(callback) {
            check(id == epoch.get() && status(false).active && tailnet.view.state == "idle")
            check(selected?.let(catalog::valid) == true)
            check(local == null)
            check(!funnel || !session.control)
            publicMode = funnel
            try {
                tailnet.start(checkNotNull(proof).encodedKey(), funnel)
                if (id != epoch.get() || !session.active) closeNetwork()
            } catch (failure: Exception) {
                closeNetwork()
                throw failure
            }
        }
    }

    fun disconnectNetwork(callback: (Result<Unit>) -> Unit) =
        networkAction(callback) { closeNetwork() }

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
            val engine = checkNotNull(currentEngine)
            val log = activityLog
            val item = checkNotNull(actions.decide(id, true))
            actionWorker.execute {
                val result = engine.deliver(item)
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
        local = null
        currentEngine = null
        proof = null
        closeNetwork()
        selected = null
        ControlService.bindPort(null)
        server?.stop()
        server = null
    }

    fun start(target: String, control: Boolean, callback: (Result<ControlStatus>) -> Unit,
              features: Set<Feature> = emptySet(), extra: Set<String> = emptySet()) {
        val id = epoch.incrementAndGet()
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
                check(control || features.none { it in setOf(Feature.SWITCH, Feature.REPEAT, Feature.AI) })
                check((Feature.SWITCH in features) == extra.isNotEmpty() && target !in extra && extra.size <= 2)
                val extension = if (features.isEmpty()) null else {
                    val targets = extra.associateWith(catalog::resolve) + (target to app)
                    val grant = Grant(targets.keys, features, SystemClock.elapsedRealtime() + 600_000)
                    LocalFeatures(grant, targets, target, granted, catalog::valid, bind = { next ->
                        val port = AndroidScreenPort(next.name)
                        val read = { granted() && catalog.valid(next) }
                        val write = { read() && session.control }
                        ControlService.bindPort(port)
                        ControlEngine(port, read, write, next.name, next.label, PlatformCommands(next, write))
                    }, revoke = {
                        if (epoch.compareAndSet(id, id + 1)) worker.execute {
                            if (selected === app) { session.stop(); closeServer() }
                        }
                    })
                }
                local = extension
                val writable = { granted() && session.control }
                val port = AndroidScreenPort(target)
                if (extension == null) ControlService.bindPort(port)
                val engine = extension?.engine ?: ControlEngine(port, granted, writable, target, app.label,
                    PlatformCommands(app, writable), actions,
                    approvedLaunch = { valid -> PlatformCommands(app) { granted() && valid() }.open() })
                currentEngine = engine
                activityLog = ActivityLog()
                proof = BridgeProof { tailnet.running && granted() }
                val next = LocalMcpServer(engine, activityLog, proof, local = extension, oauth = ::currentOAuth, pair = ::approvePrivate,
                    inventory = { inventory.take(currentOAuth()?.accessId()) })
                next.start { header ->
                    granted() && if (publicMode) currentOAuth()?.authorize(header) == true
                    else session.authorize(header) || privateAccess(header)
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
