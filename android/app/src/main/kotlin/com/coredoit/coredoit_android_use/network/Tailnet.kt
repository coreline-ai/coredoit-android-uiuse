package com.coredoit.coredoit_android_use.network

import java.io.File
import com.coredoit.coredoit_android_use.BuildConfig
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Protocol messages are never sent to logcat. Login URLs stay in native memory. */
internal object TailnetUrl {
    fun login(value: String): Boolean = runCatching {
        val uri = URI(value)
        value.length <= 2048 && uri.scheme == "https" &&
            uri.rawAuthority in setOf("login.tailscale.com", "controlplane.tailscale.com") &&
            uri.rawFragment == null && uri.rawPath.matches(Regex("/a/[A-Za-z0-9_-]+"))
    }.getOrDefault(false)

    fun setup(value: String) = value.matches(
        Regex("https://(login|console)[.]tailscale[.]com/f/funnel[?]node=[A-Za-z0-9_-]{1,128}"))

    fun endpoint(value: String) = value.length <= 270 &&
        value.matches(Regex("https://[a-z0-9-]+[.][a-z0-9-]+[.]ts[.]net/mcp"))
}

/** [lost] is told when the network process ended without being asked to; it may be called from any thread. */
internal class Tailnet(private val binary: File, private val directory: File, private val lost: () -> Unit = {}) {
    data class View(val state: String, val url: String? = null)
    private val idle = View(if (binary.isFile && binary.canExecute()) "idle" else "unavailable")
    @Volatile var view = idle
        private set(value) {
            field = value
            // Only locally defined state names. Never log URL, protocol line or credentials.
            if (com.coredoit.coredoit_android_use.BuildConfig.DEBUG &&
                com.coredoit.coredoit_android_use.Lab.restricted) {
                android.util.Log.i("CoredoitNet", value.state)
            }
        }
    // DNS progress must not replace View: its identity binds the OAuth grant.
    @Volatile var dnsState: String? = null
        private set
    private var isPublic = false
    @Volatile private var probe: Process? = null
    @Volatile var setupState: String? = null
        private set
    private var approval: String? = null
    private var checkedAt = 0L

    @Synchronized fun setupUrl(): String {
        check(view === idle && setupState == "setup")
        check(android.os.SystemClock.elapsedRealtime() - checkedAt < 300_000)
        return checkNotNull(approval)
    }

    private fun resetCheck() {
        probe?.destroyForcibly()?.waitFor(1, TimeUnit.SECONDS)
        probe = null
        setupState = null
        approval = null
    }

    @Synchronized fun checkSetup(key: String) {
        check(view === idle && idle.state == "idle" && child == null && probe == null)
        resetCheck()
        if (!File(directory, "tailscaled.state").isFile) {
            setupState = "login"
            return
        }
        val process = builder("--check-funnel").start()
        probe = process
        setupState = "checking"
        thread(name = "coredoit-check", isDaemon = true) {
            val line = runCatching {
                process.outputStream.write((key + "\n").toByteArray(Charsets.US_ASCII))
                process.outputStream.flush()
                check(process.waitFor(35, TimeUnit.SECONDS) && process.exitValue() == 0)
                process.inputStream.bufferedReader().use { it.readLine() }
            }.getOrNull()
            if (process.isAlive) process.destroyForcibly()
            runCatching { process.outputStream.close() }
            runCatching { process.inputStream.close() }
            synchronized(this@Tailnet) {
                if (probe !== process) return@synchronized
                probe = null
                val raw = line?.removePrefix("CHECK setup ").orEmpty()
                checkedAt = android.os.SystemClock.elapsedRealtime()
                setupState = when {
                    line == "CHECK login" -> "login"
                    line == "CHECK enabled" -> "enabled"
                    line == "CHECK admin" -> "admin"
                    line?.startsWith("CHECK setup ") == true && TailnetUrl.setup(raw) -> {
                        approval = raw
                        "setup"
                    }
                    else -> "error"
                }
            }
        }
    }
    @Volatile private var child: Process? = null
    @Volatile private var login: String? = null
    val running get() = child?.isAlive == true

    private fun builder(mode: String) = ProcessBuilder(binary.path, mode, directory.path)
            .apply {
                environment().clear()
                environment()["HOME"] = directory.path
                environment()["TMPDIR"] = directory.path
            }.redirectError(ProcessBuilder.Redirect.to(File("/dev/null")))
    fun loginUrl(): String {
        check(view.state in setOf("login", "setup") && running)
        return checkNotNull(login)
    }

    // Invoked only by the same worker that owns the MCP listener.
    @Synchronized fun start(key: String, publicMode: Boolean = false) {
        check(idle.state == "idle" && child == null)
        check(directory.isDirectory || directory.mkdir())
        android.system.Os.chmod(directory.path, 448) // 0700, under noBackupFilesDir
        resetCheck()
        val mode = when {
            !publicMode -> "--connect"
            BuildConfig.DEBUG && com.coredoit.coredoit_android_use.Lab.restricted -> com.coredoit.coredoit_android_use.Lab.mode
            else -> "--funnel"
        }
        val process = builder(mode).start()
        isPublic = publicMode
        child = process
        view = View("starting")
        try {
            process.outputStream.write((key + "\n").toByteArray(Charsets.US_ASCII))
            process.outputStream.flush()
            thread(name = "coredoit-tailnet", isDaemon = true) {
                try {
                    process.inputStream.bufferedReader().use { lines ->
                        while (true) {
                            val line = lines.readLine() ?: break
                            if (!receive(process, line)) break
                        }
                    }
                } catch (_: java.io.IOException) {
                    // Closing the pipe is part of normal session termination.
                } finally {
                    failed(process)
                }
            }
        } catch (e: Exception) {
            failed(process)
            throw e
        }
    }

    @Synchronized private fun receive(process: Process, line: String): Boolean {
        if (child !== process) return false
        val url = line.substringAfter(' ', "")
        when {
            line.startsWith("AUTH ") && TailnetUrl.login(url) -> {
                login = url
                view = View("login")
            }
            isPublic && line.startsWith("SETUP ") && TailnetUrl.setup(url) -> {
                login = url
                view = View("setup")
            }
            line == "APPROVAL" -> {
                login = null
                view = View("approval")
            }
            line == "VERIFYING" -> {
                login = null
                view = View("verifying")
            }
            line.startsWith("ERROR ") -> {
                stop()
                view = View(when (line) {
                    "ERROR approval_timeout" -> "approval_timeout"
                    "ERROR login_timeout" -> "login_timeout"
                    "ERROR login" -> "login_error"
                    "ERROR https" -> "https_error"
                    "ERROR funnel_policy" -> "funnel_policy"
                    "ERROR certificate" -> "certificate_error"
                    else -> "error"
                })
                lost()
                return false
            }
            line.startsWith("READY ") && TailnetUrl.endpoint(url) -> {
                login = null
                view = View("connected", url)
            }
            isPublic && view.state == "connected" && line in setOf(
                "DNS waiting", "DNS resolved", "DNS verified", "DNS timeout"
            ) -> dnsState = url
            else -> return false
        }
        return true
    }

    @Synchronized private fun failed(process: Process) {
        if (child !== process) return
        stop()
        view = View("error")
        lost()
    }

    @Synchronized fun stop() {
        resetCheck()
        val process = child
        login = null
        child = null
        isPublic = false
        dnsState = null
        view = idle
        if (process != null) {
            runCatching { process.outputStream.close() }
            if (!process.waitFor(900, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                process.waitFor(1, TimeUnit.SECONDS)
            }
            runCatching { process.inputStream.close() }
        }
    }

    @Synchronized fun forget() {
        resetCheck()
        check(child == null)
        check(!directory.exists() || directory.deleteRecursively())
        view = idle
    }
}
