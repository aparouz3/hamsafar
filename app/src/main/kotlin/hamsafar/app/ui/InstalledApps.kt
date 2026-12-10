package hamsafar.app.ui

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class AppEntry(val label: String, val packageName: String)

/**
 * Launchable apps installed on the device (label + package). Own package
 * excluded: per-app rules for Hamsafar itself are meaningless since the
 * TUN layer disallows it anyway.
 */
suspend fun loadInstalledApps(context: Context): List<AppEntry> = withContext(Dispatchers.IO) {
    val pm = context.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    pm.queryIntentActivities(intent, 0)
        .mapNotNull { info ->
            val pkg = info.activityInfo.packageName
            if (pkg == context.packageName) return@mapNotNull null
            val label = info.loadLabel(pm).toString().ifBlank { pkg }
            AppEntry(label, pkg)
        }
        .distinctBy { it.packageName }
        .sortedBy { it.label.lowercase() }
}
