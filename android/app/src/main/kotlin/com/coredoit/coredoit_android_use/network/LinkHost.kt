package com.coredoit.coredoit_android_use.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.File
import java.net.Inet4Address
import java.security.SecureRandom

/**
 * One [Link] at a time, kept in the Wi-Fi the device is in and announced there so that a computer can find it.
 * Outside a session or a pairing screen nothing listens and nothing is announced.
 *
 * With [tailnet], the folder of its key there, it is kept in the owner's Tailscale network instead, for a device that is
 * somewhere else. That is another process: nothing that happens to it touches the one in the Wi-Fi.
 */
internal class LinkHost(private val context: Context, private val binary: File, private val version: String, private val name: String,
                        private val tailnet: File? = null) {
    private val main = Handler(Looper.getMainLooper())

    /** One session or pairing screen. The process behind it may be replaced while it lasts. */
    inner class Run internal constructor(private val mode: Link.Mode, private val proof: String, private val seed: String,
                                         private val computers: () -> List<String>, private val owner: LinkOwner) {
        private var child: Process? = null
        private var link: Link? = null
        private var wifi: Wifi? = null
        private var here: Pair<Network, String>? = null
        private var announced: Announcement? = null
        private var restarts = 0
        private var over = false

        val running get() = link?.running == true
        val view: Link.View get() = link?.view ?: Link.View("failed")
        @Volatile var outside = Outside("starting")
            private set

        internal fun begin() = synchronized(this) {
            check(tailnet == null || mode == Link.Mode.SESSION)
            spawn()
            if (tailnet == null) wifi = Wifi(context) { next -> synchronized(this) { here = next; link?.wifi(next?.second) } }
        }

        private fun spawn() {
            val process = ProcessBuilder(if (tailnet == null) listOf(binary.path, "--link") else listOf(binary.path, "--outside", tailnet.path))
                .apply {
                    environment().clear()
                    if (tailnet != null) {
                        check(tailnet.isDirectory || tailnet.mkdir())
                        android.system.Os.chmod(tailnet.path, 448) // 0700, under noBackupFilesDir
                        environment()["HOME"] = tailnet.path
                        environment()["TMPDIR"] = tailnet.path
                    }
                }
                .redirectError(ProcessBuilder.Redirect.to(File("/dev/null"))).start()
            val events = object : LinkOwner by owner {
                override fun changed(view: Link.View) {
                    announce()
                    owner.changed(view)
                }

                override fun outside(view: Outside) {
                    this@Run.outside = view
                    owner.outside(view)
                }
            }
            link = Link(process, events) { main.postDelayed({ again(process) }, 1000) }.also {
                it.start(mode, proof, seed, version, name)
                it.computers(computers())
                if (tailnet == null) it.wifi(here?.second)
            }
            child = process
        }

        /**
         * The system may end a child process at any time. The session and its grants are not in there, but the count
         * of wrong numbers is: a pairing screen ends with it instead of starting that count again.
         */
        private fun again(ended: Process) {
            if (mode == Link.Mode.PAIR) return end()
            synchronized(this) {
                if (over || child !== ended) return
                outside = Outside(if (restarts < RESTARTS) "starting" else "failed")
                if (restarts >= RESTARTS) return
                restarts++
                runCatching { spawn() }
            }
        }

        private fun announce(): Unit = synchronized(this) {
            val port = link?.view?.address?.substringAfterLast(':')?.toIntOrNull()
            val network = here?.first
            if (announced?.port == port && announced?.network == network) return
            announced?.end()
            announced = if (over || port == null || network == null) null
                else runCatching { Announcement(context, network, port, mode) }.getOrNull()
        }

        /** After the list of computers changed. */
        fun refresh() = synchronized(this) { link?.computers(computers()); Unit }

        fun renew() = synchronized(this) { link?.renew(); Unit }

        fun show(number: String?) = synchronized(this) { link?.pin(number); Unit }

        internal fun end() {
            synchronized(this) {
                if (over) return
                over = true
                wifi?.end()
                announced?.end()
                announced = null
                link?.close()
                leaving = link
            }
            // Whoever shows a number has to stop showing it.
            owner.changed(Link.View("failed"))
        }
    }

    @Volatile private var current: Run? = null
    @Volatile private var leaving: Link? = null

    /** The place in the Tailscale network is for one process at a time: waits until the last one is gone. Not for the main thread. */
    fun settle() { leaving?.awaitEnd() }

    val running get() = current?.running == true
    val view: Link.View? get() = current?.view
    /** Null while nothing runs. */
    val outside: Outside? get() = current?.outside

    @Synchronized fun open(mode: Link.Mode, proof: String, seed: String, computers: () -> List<String>, owner: LinkOwner): Run {
        close()
        if (tailnet != null) settle()
        val run = Run(mode, proof, seed, computers, owner)
        current = run
        try {
            run.begin()
        } catch (e: Exception) {
            close()
            throw e
        }
        return run
    }

    fun refresh() { current?.refresh() }

    fun renew() { current?.renew() }

    /** Without [run], whatever is open. */
    @Synchronized fun close(run: Run? = current) {
        if (run == null) return
        run.end()
        if (current === run) current = null
    }

    private companion object { const val RESTARTS = 5 }
}

/**
 * Watches for the owner's Wi-Fi itself, not for the default network: without internet the device prefers mobile data,
 * and a VPN may be on top of either.
 */
private class Wifi(context: Context, private val changed: (Pair<Network, String>?) -> Unit) : ConnectivityManager.NetworkCallback() {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val found = linkedMapOf<Network, String>()
    private var told: Pair<Network, String>? = null

    init {
        // By default a request leaves out every VPN and asks for no internet.
        manager.registerNetworkCallback(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), this)
    }

    override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
        // With the size of the network: a new computer has to be inside it.
        val address = properties.linkAddresses.firstOrNull { (it.address as? Inet4Address)?.isSiteLocalAddress == true }
            ?.let { "${it.address.hostAddress}/${it.prefixLength}" }
        if (address == null) found.remove(network) else found[network] = address
        tell()
    }

    override fun onLost(network: Network) {
        found.remove(network)
        tell()
    }

    private fun tell() {
        val next = found.entries.firstOrNull()?.let { it.key to it.value }
        if (next == told) return
        told = next
        changed(next)
    }

    fun end() { runCatching { manager.unregisterNetworkCallback(this) } }
}

/** Says where to connect, whether a number is on the screen, and nothing about whose device it is: the name is random. */
private class Announcement(context: Context, val network: Network, val port: Int, mode: Link.Mode) : NsdManager.RegistrationListener {
    private val manager = context.getSystemService(NsdManager::class.java)

    init {
        manager.registerService(NsdServiceInfo().apply {
            serviceName = "coredoit-%08x".format(SecureRandom().nextInt())
            // Other programs of the same name announce themselves as "_coredoit".
            serviceType = "_coredoit-use._tcp"
            port = this@Announcement.port
            setAttribute("v", "1")
            setAttribute("mode", mode.name.lowercase())
            if (Build.VERSION.SDK_INT >= 33) setNetwork(this@Announcement.network)
        }, NsdManager.PROTOCOL_DNS_SD, this)
    }

    fun end() { runCatching { manager.unregisterService(this) } }

    // Without an announcement the owner can still type the address, so a failure needs no answer.
    override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) = Unit
    override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) = Unit
    override fun onServiceRegistered(info: NsdServiceInfo) = Unit
    override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
}
