package com.questcast.app.handoff

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.questcast.app.protocol.AppEntry

class InstalledAppCatalog(private val context: Context) {

    fun listLaunchableApps(): List<AppEntry> {
        val pm = context.packageManager
        val selfPkg = context.packageName
        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }

        val resolved = try {
            pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
        } catch (_: Exception) {
            pm.queryIntentActivities(launcherIntent, 0)
        }

        val seen = LinkedHashMap<String, AppEntry>()
        for (info in resolved) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (pkg == selfPkg || seen.containsKey(pkg)) continue
            val label = try {
                info.loadLabel(pm)?.toString()?.trim().orEmpty()
            } catch (_: Exception) {
                ""
            }
            seen[pkg] = AppEntry(
                packageName = pkg,
                appName = label.ifEmpty { pkg }
            )
        }

        return seen.values.sortedBy { it.appName.lowercase() }
    }
}
