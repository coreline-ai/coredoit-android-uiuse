package com.coredoit.coredoit_android_use

import com.coredoit.coredoit_android_use.integration.LocalFeatures
import com.coredoit.coredoit_android_use.advanced.Feature
import com.coredoit.coredoit_android_use.advanced.Grant
import com.coredoit.coredoit_android_use.session.ActivityLog
import android.app.Application
import com.coredoit.coredoit_android_use.capture.ProjectionService
import com.coredoit.coredoit_android_use.session.DeviceSeed
import com.coredoit.coredoit_android_use.session.LinkedComputers
import com.coredoit.coredoit_android_use.session.PairRequest
import com.coredoit.coredoit_android_use.session.PrivateWindow
import com.coredoit.coredoit_android_use.session.RecordStore
import com.coredoit.coredoit_android_use.session.ScreenHold
import com.coredoit.coredoit_android_use.session.SessionAccess
import com.coredoit.coredoit_android_use.session.SessionAccess.Recipient
import com.coredoit.coredoit_android_use.session.SessionEnd
import com.coredoit.coredoit_android_use.session.approvalScope
import com.coredoit.coredoit_android_use.session.SessionEnd.Reason
import com.coredoit.coredoit_android_use.session.TrustGate
import com.coredoit.coredoit_android_use.session.TrustedClients
import com.coredoit.coredoit_android_use.session.TrustedStore
import com.coredoit.coredoit_android_use.session.launcherIntent
import com.coredoit.coredoit_android_use.session.opensOnApproval
import com.coredoit.coredoit_android_use.oauth.Provider
import com.coredoit.coredoit_android_use.oauth.StaticClient
import com.coredoit.coredoit_android_use.engine.ActionConsent
import com.coredoit.coredoit_android_use.oauth.OAuthService
import com.coredoit.coredoit_android_use.network.Link
import com.coredoit.coredoit_android_use.network.LinkHost
import com.coredoit.coredoit_android_use.network.LinkOwner
import com.coredoit.coredoit_android_use.network.Outside
import com.coredoit.coredoit_android_use.network.Tailnet
import com.coredoit.coredoit_android_use.network.Welcome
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
            File(noBackupFilesDir, "tailnet"), ::networkLost)
    }
    @Volatile private var publicMode = false
    @Volatile private var restrictedActions = false
    // The owner's switch for full control over the public address: a new object per choice, never saved.
    @Volatile private var publicControl: Any? = null
    private val access: SessionAccess = SessionAccess({ trusted.active(it) || linked.active(it) }, { trusted.idOf(it) })
    private var published by access::published
    private var wireless by access::wireless
    private fun mayControl() = access.mayControl(session.control) { currentOAuth()?.canControl() == true }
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

    internal fun scopeSummary(control: Boolean) =
        approvalScope(control, local?.let { ext -> Feature.entries.filter(ext::has).toSet() }.orEmpty())

    /** The selected app first, then the ones this session may switch to: label and package. */
    internal fun sessionApps(): List<Pair<String, String>> {
        val first = selected ?: return emptyList()
        val others = local?.let { ext -> ext.packages.mapNotNull(ext::pinned) }.orEmpty().filter { it.name != first.name }
        return (listOf(first) + others).map { it.label to it.name }
    }

    internal fun sessionMs() = session.remainingMs()

    private val pairingLock = Any()

    private fun currentOAuth(): OAuthService? = synchronized(pairingLock) {
        val view = tailnet.view
        val url = view.url ?: return null
        if (!publicMode || !session.active || session.control != (publicControl != null) || !tailnet.running) return null
        val id = epoch.get()
        oauth ?: OAuthService(url.removeSuffix("/mcp"), optionalClients, restrictedClient = Lab.restricted,
            restrictedActions = restrictedActions, control = { publicControl }) {
            id == epoch.get() && publicMode && tailnet.view === view && tailnet.running &&
                session.active && session.control == (publicControl != null) && ControlService.ready()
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

    private fun newCredential(): String = java.util.Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(16).also(java.security.SecureRandom()::nextBytes))

    /** Computers the owner chose to remember. This skips the number only; the owner still starts every session. */
    private val trusted by lazy {
        TrustedClients(TrustedStore(File(noBackupFilesDir, "trusted-computers")), System::currentTimeMillis).also { list ->
            // Removing a computer also ends the session it is using.
            list.onRemoved = { client ->
                val id = epoch.get()
                if (access.heldBy(client)) stopIfCurrent(id, Reason.USER)
            }
        }
    }

    // The owner's own computers in the same Wi-Fi. Tailscale has no part in this, and neither affects the other.
    private val link by lazy { linkHost(null) }

    // The same computers, when this device is somewhere else. Its place in the Tailscale network is that of the older
    // way, and the two are never open together.
    private val outside by lazy { linkHost(File(noBackupFilesDir, "tailnet")) }

    private fun linkHost(tailnet: File?) = LinkHost(this, File(applicationInfo.nativeLibraryDir, "libcoredoit_tsnet.so"),
        BuildConfig.VERSION_NAME,
        android.provider.Settings.Global.getString(contentResolver, android.provider.Settings.Global.DEVICE_NAME)
            ?.takeIf(String::isNotBlank) ?: android.os.Build.MODEL, tailnet)
    private val linked by lazy {
        LinkedComputers(RecordStore(File(noBackupFilesDir, "linked-computers")), System::currentTimeMillis,
            SystemClock::elapsedRealtime).also { list ->
            list.onRemoved = { client ->
                val id = epoch.get()
                if (access.heldBy(client)) stopIfCurrent(id, Reason.USER)
            }
        }
    }
    private val seed by lazy { DeviceSeed(File(noBackupFilesDir, "device-seed")) }

    private val previousFile by lazy { File(noBackupFilesDir, "previous-way") }
    private val linkable = BuildConfig.NETWORK_EDITION && !Lab.restricted && !Lab.usb

    /**
     * The bridge that compares a number in the private network, instead of [link]. Never both: each would take the
     * session away from the other. Off until the owner turns it on.
     */
    internal val previousWay get() = !linkable || previousFile.exists()

    internal fun setPreviousWay(on: Boolean, callback: (Result<Unit>) -> Unit) = networkAction(callback) {
        check(linkable && idleEpoch() != null && standby == null)
        closePairing()
        endSetup()
        if (on) previousFile.writeText("") else check(!previousFile.exists() || previousFile.delete())
    }

    private fun openLink(mode: Link.Mode, key: String, owner: LinkOwner, host: LinkHost = link): LinkHost.Run {
        // A check of the older way may still be using this device's place in the Tailscale network.
        if (host === outside) tailnet.stop()
        // Without its old secret this is another device to every computer, so none of them can come back.
        val secret = seed.read { linked.clear() }
        return try {
            host.open(mode, key, java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(secret),
                if (host === link) linked::keys else linked::lasting, owner)
        } finally {
            secret.fill(0)
        }
    }

    /** Lets the saved computers into this session, whatever it allows. If that fails the session goes on without them. */
    private fun admitComputers(id: Long) {
        endSetup()
        if (previousWay || publicMode || published || epoch.get() != id || linked.keys().isEmpty()) return
        val key = proof ?: return
        val name = newCredential()
        linked.sessionStarted()
        runCatching { openLink(Link.Mode.SESSION, key.encodedKey(), Admitting(id, name, near = true)) }
        reachOutside = { openLink(Link.Mode.SESSION, key.encodedKey(), Admitting(id, name, near = false), outside) }
        if (outsideOn && linked.lasting().isNotEmpty()) runCatching { reachOutside?.invoke() }
    }

    /** Opens the way outside for the session of now, or is null without one. */
    @Volatile private var reachOutside: (() -> Unit)? = null

    private inner class Admitting(private val id: Long, private val name: String, private val near: Boolean) : LinkOwner {
        override fun welcome(key: String) =
            if (near || lasting(key)) welcome(id, name, key).also { it.outside = whereOutside(key) } else Welcome(Welcome.NO_SESSION)
        override fun ask(key: String, on: Boolean, renew: Boolean) = answerOutside(key, on && near, renew)
        override fun outside(view: Outside) = noted(view)
    }

    /**
     * Whether saved computers also reach this device from other networks, in every session until the owner turns that
     * off. It lets nobody in who could not come in the Wi-Fi: a number never works out there.
     */
    private val outsideFile by lazy { File(noBackupFilesDir, "outside") }
    private val outsideOn get() = !previousWay && outsideFile.exists()

    /** Keeps when the login ends, to say so before the owner is away and finds out. */
    private fun noted(view: Outside) {
        trustedChanges++
        if (view.state != "on") return
        worker.execute { if (outsideOn && loginEnds() != view.expires) runCatching { outsideFile.writeText(view.expires.toString()) } }
    }

    private fun loginEnds() = runCatching { outsideFile.readText().toLong() }.getOrDefault(0)

    private fun lasting(key: String) = linked.find(key)?.id != null

    private fun whereOutside(key: String): String {
        if (!outsideOn || !lasting(key)) return "off"
        val now = outside.outside ?: return ""
        return if (now.url != null && now.state != "on") "login" else now.address.orEmpty()
    }

    /** The owner turned it on or logs in on a computer they saved before. This runs on the link's thread. */
    private fun answerOutside(key: String, on: Boolean, renew: Boolean): Outside {
        val computer = linked.find(key)?.takeIf { it.id != null } ?: return Outside("off")
        if (on && !(outsideOn && outside.running)) {
            worker.execute {
                if (outsideOn && outside.running) return@execute
                val news = !outsideOn
                if (runCatching { turnOutside(true) }.isFailure || !news) return@execute
                main.post {
                    android.widget.Toast.makeText(this, "${computer.name} 컴퓨터에서 ‘밖에서도 쓰기’를 켰습니다", android.widget.Toast.LENGTH_LONG).show()
                }
            }
            return Outside("starting")
        }
        if (!outsideOn) return Outside("off")
        if (renew) outside.renew()
        return outside.outside ?: Outside("starting")
    }

    private fun turnOutside(on: Boolean) {
        check(!previousWay)
        trustedChanges++
        if (!on) {
            endSetup()
            outside.close()
            check(!outsideFile.exists() || outsideFile.delete())
            return
        }
        val before = outsideFile.exists()
        if (!before) outsideFile.writeText("")
        try {
            // A session without a saved computer has nobody to let in.
            if (session.active) reachOutside?.invoke() else setUp()
        } catch (e: Exception) {
            if (!before) outsideFile.delete()
            throw e
        }
    }

    @Volatile private var setup: Any? = null

    /**
     * Without a session: long enough for the owner to log in, here or on a computer they saved. Computers can connect
     * meanwhile, but there is no session to use.
     */
    private fun setUp() {
        check(idleEpoch() != null && standby == null && pairing == null)
        endSetup()
        val mine = Any()
        val key = BridgeProof { false }.encodedKey()
        val owner = object : LinkOwner {
            override fun welcome(key: String) = Welcome(Welcome.NO_SESSION).also { it.outside = whereOutside(key) }
            override fun ask(key: String, on: Boolean, renew: Boolean) = answerOutside(key, false, renew)
            override fun outside(view: Outside) {
                noted(view)
                // The computers still have to hear where this device is.
                if (view.state == "on" && view.url == null) {
                    // A page to log in at may still come, and the login ends with another change.
                    worker.schedule({ if (setup === mine && outside.outside?.url == null) endSetup() }, 30, TimeUnit.SECONDS)
                }
            }
        }
        setup = mine
        try {
            openLink(Link.Mode.SESSION, key, owner, outside)
        } catch (e: Exception) {
            setup = null
            throw e
        }
        if (linked.keys().isNotEmpty()) runCatching { openLink(Link.Mode.SESSION, key, owner) }
        worker.schedule({ if (setup === mine) endSetup() }, 10, TimeUnit.MINUTES)
    }

    private fun endSetup() {
        if (setup == null) return
        setup = null
        if (pairing == null) link.close()
        outside.close()
        trustedChanges++
    }

    internal fun setOutside(on: Boolean, callback: (Result<Unit>) -> Unit) = networkAction(callback) { turnOutside(on) }

    /** Begins a login for the owner in front of this device, whether or not a session runs. */
    internal fun loginOutside(callback: (Result<Unit>) -> Unit) = networkAction(callback) {
        check(outsideOn)
        if (outside.running) outside.renew() else setUp()
    }

    /** For the browser of this device. */
    internal fun outsideLogin(): String = checkNotNull(outside.outside?.url)

    /** This device leaves the Tailscale network. The computers in the Wi-Fi stay saved. */
    internal fun forgetOutside(callback: (Result<Unit>) -> Unit) = networkAction(callback) {
        check(linkable && !outsideOn && !session.active && tailnet.view.state in setOf("idle", "unavailable"))
        endSetup()
        outside.close()
        outside.settle()
        tailnet.forget()
        // The older way knows its computers by their place in that network.
        trusted.clear()
        trustedChanges++
    }

    private fun internet(): String {
        val manager = getSystemService(android.net.ConnectivityManager::class.java)
        val now = manager.getNetworkCapabilities(manager.activeNetwork) ?: return "none"
        return when {
            now.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) -> "portal"
            now.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> "ok"
            else -> "none"
        }
    }

    private fun outsideInfo(): Map<String, Any?> = (outside.outside ?: Outside(if (outsideOn) "ready" else "off")).let {
        mapOf("on" to outsideOn, "state" to it.state, "login" to (it.url != null), "account" to it.account,
            "expires" to if (it.expires == 0L && outsideOn) loginEnds() else it.expires,
            "internet" to internet(), "registered" to File(noBackupFilesDir, "tailnet/tailscaled.state").exists())
    }

    private fun welcome(id: Long, name: String, key: String): Welcome {
        fun live() = epoch.get() == id && session.active && !publicMode && !published &&
            server?.running == true && ControlService.ready()
        val none = Welcome(Welcome.NO_SESSION)
        if (!live()) return none
        val computer = linked.find(key) ?: return none
        val scope = local
        val browse = scope?.has(Feature.BROWSE) == true
        var fresh = false
        val recipient = access.join(key, computer.id, computer.name, ::newCredential) {
            // What was asked for before belonged to nobody known.
            if (browse) actions.enable(false)
            scope?.discardImage()
            fresh = true
        } ?: return Welcome(Welcome.HELD)
        if (!live() || local !== scope) {
            if (wireless === recipient) wireless = null
            return none
        }
        linked.came(computer)
        if (fresh) {
            if (browse) actions.enable(true)
            trustedChanges++
        }
        return Welcome(Welcome.READY, name, recipient.credential)
    }

    @Volatile private var pairing: Pair<LinkOwner, LinkHost.Run>? = null

    /** Takes a computer that knows [number]. It opens no session, and none can be running. */
    internal fun beginPairing(number: String?, owner: LinkOwner, callback: (Result<Unit>) -> Unit) = networkAction(callback) {
        check(!previousWay && idleEpoch() != null && standby == null)
        endSetup()
        // The request key is for sessions only. Nothing answers to this one.
        pairing = owner to openLink(Link.Mode.PAIR, BridgeProof { false }.encodedKey(), owner)
        pairing?.second?.show(number)
    }

    internal fun showNumber(number: String?) { worker.execute { pairing?.second?.show(number) } }

    internal fun endPairing(owner: LinkOwner) { worker.execute { closePairing(owner) } }

    private fun closePairing(owner: LinkOwner? = pairing?.first) {
        pairing?.takeIf { it.first === owner }?.let {
            pairing = null
            link.close(it.second)
        }
    }

    internal fun keepComputer(key: String, name: String, once: Boolean): LinkedComputers.Kept =
        linked.add(key, name, once).also { trustedChanges++ }

    internal fun linkInfo(callback: (Result<Map<String, Any?>>) -> Unit) = networkAction(callback) {
        mapOf("available" to linkable, "previousWay" to previousWay, "guest" to linked.guest(), "outside" to outsideInfo(), "computers" to linked.list().map {
            mapOf("id" to it.id, "name" to it.name, "used" to it.used, "expired" to linked.expired(it.id))
        })
    }

    /** Null forgets the computer that was let in once. */
    internal fun forgetLinked(id: String?, callback: (Result<Unit>) -> Unit) = networkAction(callback) {
        try {
            if (id != null) linked.remove(id) else {
                check(!session.active)
                linked.sessionEnded()
            }
        } finally {
            val none = linked.lasting().isEmpty()
            if (pairing == null && linked.keys().isEmpty()) link.close() else link.refresh()
            if (setup == null && none) outside.close() else outside.refresh()
        }
    }

    /** Tells the open list to load again. */
    @Volatile private var trustedChanges = 0

    internal fun trustedComputers(callback: (Result<List<Map<String, Any>>>) -> Unit) = networkAction(callback) {
        trusted.list().map {
            mapOf("id" to it.id, "name" to it.name, "created" to it.created, "used" to it.used, "expired" to trusted.expired(it.id))
        }
    }

    internal fun forgetComputer(id: String, callback: (Result<Unit>) -> Unit) = networkAction(callback) { trusted.remove(id) }

    private fun trustGate(id: Long, granted: () -> Boolean) = TrustGate(trusted,
        host = { tailnet.view.url?.removePrefix("https://")?.removeSuffix("/mcp") },
        generation = {
            tailnet.view.takeIf { !publicMode && !published && it.state == "connected" && tailnet.running && granted() }
                ?.let { listOf(id, it, local?.active ?: session.target) }
        }, clock = SystemClock::elapsedRealtime) { entry, peer -> connectTrusted(id, entry, peer) }

    /** What an approved number gives, but never taking over another computer's connection: that needs the owner. */
    private fun connectTrusted(id: Long, entry: TrustedClients.Entry, peer: String): String? {
        val view = tailnet.view
        val scope = local
        if (!access.free(peer)) return null
        val recipient = Recipient(view, newCredential(), peer, entry.id, silent = entry.name)
        if (scope?.has(Feature.BROWSE) == true) actions.enable(false)
        scope?.discardImage()
        access.hold(recipient)
        if (epoch.get() != id || !session.active || publicMode || published || tailnet.view !== view || !tailnet.running ||
            local !== scope || !ControlService.ready()) {
            if (wireless === recipient && !stopIfCurrent(id)) wireless = null
            return null
        }
        if (scope?.has(Feature.BROWSE) == true) actions.enable(true)
        trustedChanges++
        return recipient.credential
    }

    /** Returns the credential, followed by a registration only when the owner chose to remember [join]. */
    private fun approvePrivate(number: String, join: PairRequest.Join? = null): String? {
        val view = tailnet.view
        if (publicMode || published || view.state != "connected" || !tailnet.running) return null
        val id = epoch.get()
        val scope = local
        val initial = wireless
        val credential = newCredential()
        val recipient = Recipient(view, credential, join?.peer)
        fun live(token: String) = epoch.get() == id && session.token == token &&
            !publicMode && tailnet.view === view && tailnet.running && local === scope && ControlService.ready()
        fun rotate() {
            if (scope?.has(Feature.BROWSE) == true) actions.enable(false)
            scope?.discardImage()
            access.hold(recipient)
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
                        check(opensOnApproval(pinned.name, session.target, session.control, scope.packages) && catalog.resolve(pinned.name) == pinned &&
                            live(token) && wireless === initial &&
                            UsbApprovalProvider.foreground === activity && !activity.isFinishing &&
                            !activity.isDestroyed && UsbApprovalProvider.dialog?.window?.decorView?.hasWindowFocus() == true)
                        rotate()
                        activity.startActivity(launcherIntent(pinned.component))
                    }
                    live(token)
                }.getOrDefault(false)
            }
        val room = join?.let { trusted.room(it.peer) }
        val answer = UsbApprovalProvider.prompt(number, openTarget = openTarget, remember = join?.name, room = room == true)
        val approved = answer.getString("grant")
        if (approved == null || !live(approved) ||
            wireless !== (if (openTarget == null) initial else recipient)) {
            if (wireless === recipient) stopIfCurrent(id)
            return null
        }
        if (openTarget == null) rotate()
        if (scope?.has(Feature.BROWSE) == true && session.active) actions.enable(true)
        val registration = if (join == null || !answer.getBoolean("remember")) null
            else trusted.register(join.name, join.peer) { recipient.client = it }
        if (registration != null) trustedChanges++
        return if (registration == null) credential else "$credential $registration"
    }

    private fun privateAccess(header: String?) = access.accepts(header, tailnet.view, tailnet.running)

    private fun closeNetwork() {
        // A pairing screen is no session: what ends one, such as accessibility going off, leaves the other alone.
        if (pairing == null && setup == null) link.close()
        reachOutside = null
        if (setup == null) outside.close()
        wireless = null
        local?.discardImage()
        inventory.clear()
        actions.enable(false)
        val old = synchronized(pairingLock) {
            publicMode = false
            publicControl = null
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

    internal fun saveLastSettings(target: String, control: Boolean, features: Set<Feature>, apps: Set<String>, private: Boolean,
                                  minutes: Int = SessionManager.DEFAULT_MINUTES) {
        catalogWorker.execute {
            runCatching {
                val ids = (listOf(target) + apps.sorted()).map { name ->
                    catalog.resolve(name).let { listOf(it.name, it.uid, it.updated).joinToString(":") }
                }
                lastSettingsFile.writeText(org.json.JSONObject()
                    .put("apps", org.json.JSONArray(ids)).put("control", control)
                    .put("features", org.json.JSONArray(features.map { it.name }.sorted()))
                    .put("private", private).put("minutes", minutes).toString())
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
                    "control" to json.getBoolean("control"), "private" to json.getBoolean("private"),
                    "minutes" to json.optInt("minutes", SessionManager.DEFAULT_MINUTES).also { check(it in SessionManager.MINUTES) })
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
        activity.startActivity(launcherIntent(target.component))
    }

    fun listApps(callback: (Result<List<AppEntry>>) -> Unit) {
        catalogWorker.execute {
            val result = runCatching { catalog.list() }
            main.post { callback(result) }
        }
    }

    /** For the picker on this device only; an icon is never sent to a client. */
    internal fun appIcon(name: String, callback: (ByteArray?) -> Unit) {
        catalogWorker.execute {
            val bytes = runCatching { catalog.icon(name) }.getOrNull()
            main.post { callback(bytes) }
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

    private val ending = SessionEnd(onEnd = { reason, label, minutes ->
        main.post { if (!session.active) sessionNotice.ended(reason, label, minutes) }
    })
    private val sessionNotice by lazy { SessionNotice(this) }
    private val screenHold by lazy {
        // An overlay window would trip the engine's own covered-screen check, so this is a wake lock.
        @Suppress("DEPRECATION")
        val lock = getSystemService(android.os.PowerManager::class.java)
            .newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "coredoit:session")
            .apply { setReferenceCounted(false) }
        ScreenHold(object : ScreenHold.Lock {
            override fun acquire(ms: Long) = lock.acquire(ms)
            override fun release() { if (lock.isHeld) lock.release() }
        })
    }

    override fun onCreate() {
        super.onCreate()
        ControlService.onRevoked = { reason -> stop(reason) }
        session.onChange = { target ->
            // Neither a new session nor an ended one is held.
            paused = false
            main.post {
                screenHold.follow(if (target == null) 0 else session.remainingMs())
                if (target == null) sessionNotice.cancel()
                else sessionNotice.show(selected?.takeIf { it.name == target }?.label ?: target, session.remainingMs())
            }
        }
    }

    /** The owner holds the AI back without ending the session. Its time runs on, and only this device lets it go on. */
    @Volatile private var paused = false

    internal fun pause(on: Boolean) {
        if (!session.active || standby != null) return
        paused = on
        if (on) local?.discardImage()
        val name = local?.active ?: session.target ?: return
        main.post { if (session.active) sessionNotice.show(local?.pinned(name)?.label ?: selected?.label ?: name, session.remainingMs(), paused) }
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

    /** For the session screen only: time left and whether an AI is connected, or why the last session ended. */
    fun sessionInfo(): Map<String, Any> {
        standby?.let { window ->
            return mapOf("remainingMs" to window.remainingMs(), "aiConnected" to (window.current() != null))
        }
        val active = server?.running == true && session.active && ControlService.ready()
        // The computers and the way outside also change without a session.
        if (!active) return ending.last() + ("trustedChanges" to trustedChanges)
        return mapOf("remainingMs" to session.remainingMs(), "totalMs" to session.totalMs, "paused" to paused,
            "aiConnected" to (wireless != null || currentOAuth()?.clientName() != null),
            "publicControl" to (publicControl != null), "clientControl" to (currentOAuth()?.canControl() == true),
            "link" to (link.view?.state ?: "off"), "outside" to outsideInfo()) +
            // Shown because nobody saw a number: which remembered computer holds this session.
            listOfNotNull(wireless?.silent?.let { "remembered" to it }, "trustedChanges" to trustedChanges)
    }

    fun checkSetup(callback: (Result<Unit>) -> Unit) =
        networkAction(callback) {
            endSetup()
            check(!outside.running)
            outside.settle()
            tailnet.checkSetup(BridgeProof().encodedKey())
        }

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
                       expectedEpoch: Long? = null, search: Boolean = false, control: Boolean = false) {
        val id = expectedEpoch ?: epoch.get()
        networkAction(callback) {
            check(standby == null && id == epoch.get() && status(false).active && tailnet.view.state == "idle")
            check(funnel || previousWay)
            // The internet path stays as short as it was; the longer sessions are for the private network and USB.
            check(!funnel || session.totalMs <= SessionManager.DEFAULT_MINUTES * 60_000L)
            check(selected?.let(catalog::valid) == true)
            val ext = local
            if (ext != null) {
                check(!Lab.restricted && ext.networkEligible(funnel && !control))
                if (funnel) actions.enable(false)
            }
            // Without the separate choice a control session or an app group is never published.
            check(!funnel || (session.control == control && (control || ext?.has(Feature.SWITCH) != true)))
            check(!published || control)
            check(!control || (funnel && !search && !Lab.restricted && !Lab.usb && ext?.has(Feature.IMAGE) == true))
            if (funnel && Lab.restricted) check(session.target == Lab.target)
            check(!search || (BuildConfig.DEBUG && Lab.restricted &&
                funnel && expectedEpoch != null && session.target == Lab.target))
            restrictedActions = search
            published = published || control
            publicControl = if (control) Any() else null
            publicMode = funnel
            if (funnel) {
                // A public service and a computer of the owner never share a session.
                link.close()
                reachOutside = null
                outside.close()
                outside.settle()
                if (wireless != null) ext?.discardImage()
                wireless = null
            }
            try {
                tailnet.start(checkNotNull(proof).encodedKey(), funnel)
                check(id == epoch.get() && session.active)
            } catch (failure: Exception) {
                closeNetwork()
                admitComputers(id)
                throw failure
            }
        }
    }

    fun disconnectNetwork(callback: (Result<Unit>) -> Unit) =
        networkAction(callback) {
            check(standby == null)
            // Turning public control off also ends the session, so nothing falls back to another grant.
            if (published || wireless != null && !publicMode && !Lab.restricted && !Lab.usb) {
                epoch.incrementAndGet()
                ending.end(Reason.USER)
                session.stop()
                actions.enable(false)
                closeServer()
            } else {
                closeNetwork()
                if (session.active && local?.has(Feature.BROWSE) == true) actions.enable(true)
                admitComputers(epoch.get())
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
                    // A read that is still running must not use up what the owner just approved.
                    else scope.serial({ actions.valid(item) }) {
                        if (scope.engine !== engine) com.coredoit.coredoit_android_use.engine.contract.Outcome("not_sent", "stale_snapshot")
                        else engine.deliver(item)
                    }
                } catch (e: Exception) {
                    // Busy is only ever said before anything ran.
                    if ((e as? com.coredoit.coredoit_android_use.engine.contract.Refused)?.code == "busy")
                        com.coredoit.coredoit_android_use.engine.contract.Outcome("not_sent", "busy")
                    else com.coredoit.coredoit_android_use.engine.contract.Outcome("unknown", "interrupted")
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

    /** Name shown for a request that wants control without prompts; null for every other request. */
    internal fun pendingControl(id: String): String? =
        currentOAuth()?.pending()?.takeIf { it.id == id && it.controls }?.name

    fun approvePairing(id: String, acceptControl: Boolean = false, callback: (Result<Unit>) -> Unit) =
        networkAction(callback) { check(currentOAuth()?.approve(id, acceptControl) == true) }

    fun denyPairing(id: String, callback: (Result<Unit>) -> Unit) =
        networkAction(callback) { checkNotNull(currentOAuth()).deny(id); Unit }

    fun forgetNetwork(callback: (Result<Unit>) -> Unit) =
        networkAction(callback) {
            check(!session.active && tailnet.view.state == "idle")
            endSetup()
            outside.close()
            outside.settle()
            tailnet.forget()
            // This device gets a new tailnet identity, so no computer can find its old registration.
            trusted.clear()
        }

    // Only the single session worker creates and closes the transport.
    private fun closeServer() {
        standby?.let {
            it.close()
            standby = null
            screenHold.follow(0)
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
        published = false
        selected = null
        ControlService.bindPort(null)
        server?.stop()
        if (server != null) linked.sessionEnded()
        server = null
        ending.drop()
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
        ending.end(Reason.AI)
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

    /** Nothing can reach a private wait without its network, so it ends and says why instead of waiting on. */
    private fun networkLost() {
        worker.execute {
            // By now the owner may have stopped that wait and begun another, which has its own process.
            if (standby != null && !tailnet.running) stopIfCurrent(epoch.get(), Reason.NETWORK)
        }
    }

    /** A null reason is a failed start: the caller shows its own error. */
    internal fun stopIfCurrent(id: Long, reason: Reason? = Reason.INTERRUPTED): Boolean {
        if (!epoch.compareAndSet(id, id + 1)) return false
        if (reason == null) ending.drop() else ending.end(reason)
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
            activity.startActivity(launcherIntent(pinned.component))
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
        activity.startActivity(launcherIntent(target.component))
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
            check(previousWay && epoch.get() == id && server == null && tailnet.view.state == "idle" &&
                ControlService.ready() && !publicMode && !session.active)
            closePairing()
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
                            activity.startActivity(launcherIntent(app.component))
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
            startStandby(id, if (workflow) Lab.groupLabel else app.label, window, log, port, next, key, ::valid)
        }
    }

    private fun startStandby(id: Long, label: String, window: PrivateWindow, log: ActivityLog, port: AndroidScreenPort?,
                             next: LocalMcpServer, key: BridgeProof, valid: () -> Boolean) {
        try {
            standby = window
            ending.begin(label, window.minutes)
            main.post { sessionNotice.cancel(ended = true) }
            activityLog = log
            ControlService.bindPort(port)
            next.start { header -> valid() && window.authorize(header) }
            server = next
            check(epoch.get() == id && ControlService.ready())
            outside.settle()
            tailnet.start(key.encodedKey(), false)
            worker.schedule({ stopIfCurrent(id, Reason.EXPIRED) }, window.minutes.toLong(), TimeUnit.MINUTES)
            screenHold.follow(window.standbyMs())
            check(epoch.get() == id && ControlService.ready())
        } catch (e: Exception) {
            closeServer()
            throw e
        }
    }

    internal fun launchChoices(savedOnly: Boolean = false, callback: (List<Pair<AppCatalog.Target, Boolean>>) -> Unit) {
        check(BuildConfig.NETWORK_EDITION && !Lab.restricted && !Lab.usb && previousWay && idleEpoch() != null)
        catalogWorker.execute {
            val choices = runCatching { catalog.launchChoices(savedOnly).map { it to catalog.remembered(it) } }
                .getOrDefault(emptyList())
            main.post { callback(choices) }
        }
    }

    internal fun waitLaunch(targets: List<AppCatalog.Target>, idle: Long, callback: (Result<Unit>) -> Unit) {
        val byName = targets.associateBy { it.name }
        check(BuildConfig.NETWORK_EDITION && !Lab.restricted && !Lab.usb && previousWay)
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
            startStandby(id, "앱 실행 전용", window, log, null, next, key, ::valid)
        }
    }

    fun start(target: String, control: Boolean, callback: (Result<ControlStatus>) -> Unit,
              features: Set<Feature> = emptySet(), extra: Set<String> = emptySet(),
              idle: Long? = null, minutes: Int = SessionManager.DEFAULT_MINUTES) {
        val id = if (idle == null) epoch.incrementAndGet() else {
            if (idleEpoch() != idle || !epoch.compareAndSet(idle, idle + 1)) {
                callback(Result.failure(IllegalStateException("Session changed")))
                return
            }
            idle + 1
        }
        worker.execute {
            val result = runCatching {
                closePairing()
                endSetup()
                session.stop()
                closeServer()
                check(id == epoch.get() && ControlService.ready())
                val app = catalog.resolve(target)
                selected = app
                session.start(target, control, minutes)
                ending.begin(app.label, minutes)
                val granted = {
                    val valid = epoch.get() == id && ControlService.ready() &&
                        session.target == target && catalog.valid(app, fresh = false)
                    if (!valid && epoch.compareAndSet(id, id + 1)) {
                        ending.end(ControlService.refusal() ?: when {
                            session.target != target -> Reason.EXPIRED
                            !catalog.valid(app) -> Reason.APP_CHANGED
                            else -> Reason.INTERRUPTED
                        })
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
                    val grant = Grant(targets.keys, features, SystemClock.elapsedRealtime() + session.remainingMs())
                    LocalFeatures(grant, targets, target, granted, catalog::valid, privateOnly = {
                        !Lab.restricted && !Lab.usb && when {
                            published -> mayControl()
                            publicMode -> false
                            else -> access.ownersAlone(tailnet.view, tailnet.running)
                        }
                    }, switchable = { !published || mayControl() }, audience = {
                        when {
                            publicMode || published -> currentOAuth()?.accessId()
                            wireless != null -> wireless
                            else -> grant
                        }
                    }, bind = { next ->
                        val port = AndroidScreenPort(next.name)
                        val read = { granted() && catalog.valid(next, fresh = false) }
                        val write = { read() && mayControl() && catalog.valid(next) }
                        ControlService.bindPort(port)
                        ControlEngine(port, read, write, next.name, next.label, PlatformCommands(next) { write() && !paused },
                            actions, taskRemaining = session::remainingMs, browse = guided,
                            approvedLaunch = { valid -> PlatformCommands(next) { read() && valid() && catalog.valid(next) }.open() },
                            held = { paused })
                    }, revoke = {
                        if (epoch.compareAndSet(id, id + 1)) {
                            ending.end(Reason.INTERRUPTED)
                            worker.execute {
                                if (selected === app) { session.stop(); closeServer() }
                            }
                        }
                    })
                }
                local = extension
                if (guided) actions.enable(true)
                val writable = { granted() && mayControl() && catalog.valid(app) }
                val port = AndroidScreenPort(target)
                if (extension == null) ControlService.bindPort(port)
                val engine = extension?.engine ?: ControlEngine(port, granted, writable, target, app.label,
                    PlatformCommands(app) { writable() && !paused }, actions, taskRemaining = session::remainingMs,
                    approvedLaunch = { valid -> PlatformCommands(app) { granted() && valid() && catalog.valid(app) }.open() },
                    held = { paused })
                currentEngine = engine
                activityLog = ActivityLog()
                proof = BridgeProof { (tailnet.running || link.running || outside.running) && granted() }
                val next = LocalMcpServer(engine, activityLog, proof, local = extension, oauth = ::currentOAuth, pair = { approvePrivate(it) },
                    trust = if (Lab.restricted || Lab.usb) null else trustGate(id, granted),
                    join = if (Lab.restricted || Lab.usb) null else ::approvePrivate,
                    link = { key, header -> granted() && !publicMode && access.acceptsLink(key, header) },
                    peer = { access.owner { currentOAuth()?.accessId() } },
                    batchCloser = {
                        if (publicMode || Lab.restricted || Lab.usb) null else wireless?.let { recipient ->
                            { !publicMode && wireless === recipient && granted() && finishBatch(id) }
                        }
                    },
                    inventory = { inventory.take(currentOAuth()?.accessId()) })
                next.start { header ->
                    granted() && if (publicMode || published) currentOAuth()?.authorize(header) == true
                    else if (wireless != null) privateAccess(header)
                    else session.authorize(header)
                }
                server = next
                check(id == epoch.get() && ControlService.ready())
                worker.schedule({
                    if (epoch.compareAndSet(id, id + 1)) {
                        ending.end(Reason.EXPIRED)
                        session.stop()
                        closeServer()
                    }
                }, session.remainingMs(), TimeUnit.MILLISECONDS)
                worker.schedule({ if (epoch.get() == id) main.post { if (epoch.get() == id) sessionNotice.lastMinute(app.label) } },
                    session.remainingMs() - 60_000, TimeUnit.MILLISECONDS)
                admitComputers(id)
                status(false)
            }.onFailure {
                ending.drop()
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

    internal fun stop(reason: Reason = Reason.USER, callback: ((Result<ControlStatus>) -> Unit)? = null) {
        epoch.incrementAndGet()
        ending.end(reason)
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
