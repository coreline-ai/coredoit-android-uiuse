package com.coredoit.coredoit_android_use.session

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import com.coredoit.coredoit_android_use.bridge.AppEntry

/** Only the local picker sees installed apps. Each session receives one pinned target. */
class AppCatalog(private val context: Context) {
    private val pm = context.packageManager
    private val prefs = context.getSharedPreferences("app_policy", Context.MODE_PRIVATE)
    private fun excluded() = prefs.getStringSet("protected", emptySet()).orEmpty()
    private fun launcher() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

    private fun fixedPackages(includeHomes: Boolean = true) = buildSet {
        add(context.packageName)
        add("android")
        add("com.android.systemui")
        add("com.android.settings")
        add("com.android.packageinstaller")
        add("com.google.android.packageinstaller")
        add("com.samsung.android.packageinstaller")
        add("com.android.permissioncontroller")
        add("com.google.android.permissioncontroller")
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        pm.queryIntentActivities(home, 0).forEach {
            val system = it.activityInfo.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0
            if (includeHomes || system) add(it.activityInfo.packageName)
        }
        pm.resolveActivity(Intent(Settings.ACTION_SETTINGS), 0)?.activityInfo?.packageName?.let { add(it) }
        Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.substringBefore('/')?.let { add(it) }
    }

    /** The protected packages as of at most a second ago. Every step of a request asks, each time over several system calls. */
    private fun recentFixed(): Set<String> {
        val now = SystemClock.elapsedRealtime()
        return recent?.takeIf { now - it.first < 1000 }?.second ?: fixedPackages().also { recent = now to it }
    }
    @Volatile private var recent: Pair<Long, Set<String>>? = null

    private fun candidates(target: String? = null) =
        pm.queryIntentActivities(launcher().setPackage(target), 0)
            .filter { it.activityInfo.exported && it.activityInfo.enabled && it.activityInfo.applicationInfo.enabled }
            .distinctBy { it.activityInfo.packageName }

    private fun label(info: android.content.pm.ApplicationInfo) =
        info.loadLabel(pm).toString()
            .filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
            .trim().take(100).ifEmpty { info.packageName }

    fun list(): List<AppEntry> {
        val fixed = fixedPackages()
        val denied = excluded()
        return candidates().map {
            val name = it.activityInfo.packageName
            val label = label(it.activityInfo.applicationInfo)
            AppEntry(name, label, name in fixed || name in denied, name in fixed)
        }.sortedBy { it.label.lowercase() }
    }

    /** A small PNG of the app's launcher icon, for the picker rows. */
    fun icon(name: String, size: Int = 96): ByteArray? {
        val drawable = candidates(name).firstOrNull()?.activityInfo?.loadIcon(pm) ?: return null
        val bitmap = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(android.graphics.Canvas(bitmap))
        return java.io.ByteArrayOutputStream().also { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            .toByteArray().also { bitmap.recycle() }
    }

    fun protect(name: String, protect: Boolean) {
        require(name !in fixedPackages() && candidates(name).isNotEmpty())
        val set = excluded().toMutableSet()
        if (protect) set.add(name) else set.remove(name)
        check(prefs.edit().putStringSet("protected", set).commit())
    }

    data class Target(val component: ComponentName, val uid: Int, val updated: Long, val label: String) {
        val name get() = component.packageName
    }

    // The only exception to the HOME exclusion: exported third-party LAUNCHER
    // components, usable exclusively by the launch-only server.
    internal fun launchChoices(savedOnly: Boolean = false): List<Target> {
        val saved = if (savedOnly) prefs.getStringSet("launch_choices", emptySet()).orEmpty() else emptySet()
        if (savedOnly && saved.size !in 1..4) return emptyList()
        val names = saved.map { it.substringBefore('/') }.toSet()
        val blocked = fixedPackages(includeHomes = false) + excluded()
        return candidates().mapNotNull {
            val a = it.activityInfo
            if (savedOnly && a.packageName !in names) return@mapNotNull null
            if (a.packageName in blocked || !a.permission.isNullOrBlank()) return@mapNotNull null
            val info = try { pm.getPackageInfo(a.packageName, 0) }
                catch (_: PackageManager.NameNotFoundException) { return@mapNotNull null }
            Target(ComponentName(a.packageName, a.name), a.applicationInfo.uid, info.lastUpdateTime,
                label(a.applicationInfo))
        }.sortedBy { it.label.lowercase() }.let { targets ->
            // A shortcut must never silently drop or substitute a previously chosen app.
            if (savedOnly && targets.map { it.key() }.toSet() != saved) emptyList() else targets
        }
    }

    private fun Target.key() = "${component.flattenToString()}:$uid:$updated"
    internal fun remembered(target: Target) = target.key() in prefs.getStringSet("launch_choices", emptySet()).orEmpty()
    internal fun rememberLaunch(targets: List<Target>) {
        check(prefs.edit().putStringSet("launch_choices", targets.map { it.key() }.toSet()).commit())
    }

    internal fun launchValid(target: Target): Boolean = runCatching {
        val name = target.name
        val entry = candidates(name).single().activityInfo
        val info = pm.getPackageInfo(name, 0)
        entry.permission.isNullOrBlank() && ComponentName(entry.packageName, entry.name) == target.component &&
            entry.applicationInfo.uid == target.uid && info.lastUpdateTime == target.updated &&
            name !in excluded() && name !in fixedPackages(includeHomes = false)
    }.getOrDefault(false)

    fun resolve(name: String): Target {
        require(name.isNotBlank() && name !in fixedPackages() && name !in excluded())
        val activity = candidates(name).single().activityInfo
        require(activity.packageName == name)
        val info = pm.getPackageInfo(name, 0)
        return Target(ComponentName(name, activity.name), activity.applicationInfo.uid,
            info.lastUpdateTime, label(activity.applicationInfo))
    }

    /** The app itself is always looked up. [fresh] false is for looking only; sending something needs everything as it is now. */
    fun valid(target: Target, fresh: Boolean = true): Boolean = try {
        val info = pm.getPackageInfo(target.name, 0)
        info.applicationInfo?.uid == target.uid && info.lastUpdateTime == target.updated &&
            info.applicationInfo?.enabled == true && target.name !in excluded() &&
            target.name !in (if (fresh) fixedPackages() else recentFixed())
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }
}
