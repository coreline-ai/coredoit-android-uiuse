package com.coredoit.coredoit_android_use.session

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import com.coredoit.coredoit_android_use.bridge.AppEntry

/** Only the local picker sees installed apps. Each session receives one pinned target. */
class AppCatalog(private val context: Context) {
    private val pm = context.packageManager
    private val prefs = context.getSharedPreferences("app_policy", Context.MODE_PRIVATE)
    private fun excluded() = prefs.getStringSet("protected", emptySet()).orEmpty()
    private fun launcher() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

    private fun fixedPackages() = buildSet {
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
        pm.queryIntentActivities(home, 0).forEach { add(it.activityInfo.packageName) }
        pm.resolveActivity(Intent(Settings.ACTION_SETTINGS), 0)?.activityInfo?.packageName?.let { add(it) }
        Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.substringBefore('/')?.let { add(it) }
    }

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

    fun protect(name: String, protect: Boolean) {
        require(name !in fixedPackages() && candidates(name).isNotEmpty())
        val set = excluded().toMutableSet()
        if (protect) set.add(name) else set.remove(name)
        check(prefs.edit().putStringSet("protected", set).commit())
    }

    data class Target(val component: ComponentName, val uid: Int, val updated: Long, val label: String) {
        val name get() = component.packageName
    }

    fun resolve(name: String): Target {
        require(name.isNotBlank() && name !in fixedPackages() && name !in excluded())
        val activity = candidates(name).single().activityInfo
        require(activity.packageName == name)
        val info = pm.getPackageInfo(name, 0)
        return Target(ComponentName(name, activity.name), activity.applicationInfo.uid,
            info.lastUpdateTime, label(activity.applicationInfo))
    }

    fun valid(target: Target): Boolean = try {
        val info = pm.getPackageInfo(target.name, 0)
        info.applicationInfo?.uid == target.uid && info.lastUpdateTime == target.updated &&
            info.applicationInfo?.enabled == true && target.name !in excluded() && target.name !in fixedPackages()
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }
}
