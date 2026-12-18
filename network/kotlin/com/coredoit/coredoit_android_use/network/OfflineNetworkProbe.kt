package com.coredoit.coredoit_android_use.network

import android.content.Context
import android.os.Looper
import java.io.File
import java.util.concurrent.TimeUnit

/** Launches the installed binary only in its offline mode. Call from a worker thread. */
object OfflineNetworkProbe {
    @Synchronized
    fun run(context: Context): String {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Worker thread required" }
        val file = File(context.applicationInfo.nativeLibraryDir, "libcoredoit_tsnet.so")
        check(file.isFile && file.canExecute()) { "Missing arm64 network probe executable" }
        val process = ProcessBuilder(file.absolutePath, "--self-test")
            .redirectErrorStream(true)
            .apply { environment().clear() }
            .start()
        try {
            process.outputStream.close()
            // The offline command produces a single short line. Do not log child stderr.
            check(process.waitFor(10, TimeUnit.SECONDS)) { "Network probe timeout" }
            check(process.exitValue() == 0) { "Network probe failed (exit ${process.exitValue()})" }
            return process.inputStream.bufferedReader().use { it.readText().trim() }
        } finally {
            try {
                if (process.isAlive) {
                    process.destroyForcibly()
                    check(process.waitFor(2, TimeUnit.SECONDS)) { "Network probe did not terminate" }
                }
            } finally {
                process.inputStream.close()
                process.errorStream.close()
                process.outputStream.close()
            }
        }
    }
}
