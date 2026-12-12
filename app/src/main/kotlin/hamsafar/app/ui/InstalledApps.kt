package hamsafar.app.ui

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Package name -> label map; null until first background build. */
private val appNameCache =
    java.util.concurrent.atomic.AtomicReference<Map<String, String>?>(null)

/**
 * One installed application, ready to render.
 *
 * [icon] is pre-decoded on the IO dispatcher so the LazyColumn never does
 * bitmap work while scrolling.
 */
data class AppEntry(
    val label: String,
    val packageName: String,
    val isSystem: Boolean,
    val icon: ImageBitmap?
)

/**
 * Why the picker looked empty / short on some phones.
 *
 * Android 11+ package visibility hides most packages from
 * `getInstalledApplications()` unless the app declares QUERY_ALL_PACKAGES.
 * Samsung "Dual Messenger" / Secure Folder / work profiles live in other
 * user ids and are simply not returned for user 0 — that is expected.
 * Some OEMs (MIUI/HyperOS, ColorOS) add a *runtime* permission on top:
 * `com.android.permission.GET_INSTALLED_APPS`.
 */
data class AppListDiagnostics(
    val total: Int,
    val user: Int,
    val system: Int,
    val launcher: Int,
    val queryAllGranted: Boolean,
    val oemPermissionAvailable: Boolean,
    val oemPermissionGranted: Boolean
) {
    /** Fewer apps than launchers almost always means the list is truncated. */
    val suspicious: Boolean get() = total <= 1 || launcher > total
}

private const val TAG = "HamsafarApps"
private const val OEM_INSTALLED_APPS = "com.android.permission.GET_INSTALLED_APPS"
private const val OEM_PERMISSION_OWNER = "com.lbe.security.miui"

private class RawApp(val label: String, val packageName: String, val isSystem: Boolean, val icon: Bitmap?)

private suspend fun loadRaw(context: Context, includeSystem: Boolean): Pair<List<RawApp>, AppListDiagnostics> =
    withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val self = context.packageName
        val diag = readDiagnostics(context, pm)

        val infos = try {
            pm.getInstalledApplications(0)
        } catch (t: Throwable) {
            Log.w(TAG, "getInstalledApplications failed", t)
            emptyList()
        }

        val raw = infos.asSequence()
            .filter { it.packageName != self }
            .filter { includeSystem || (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
            .map { info ->
                val label = runCatching { pm.getApplicationLabel(info).toString() }
                    .getOrNull()?.takeIf { it.isNotBlank() } ?: info.packageName
                val icon = runCatching {
                    pm.getApplicationIcon(info).toBitmap(width = 96, height = 96)
                }.getOrNull()
                RawApp(
                    label = label,
                    packageName = info.packageName,
                    isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                    icon = icon
                )
            }
            .distinctBy { it.packageName }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
            .toList()

        Log.i(
            TAG,
            "picker: total=${diag.total} system=${diag.system} user=${diag.user} " +
                "launcher=${diag.launcher} queryAll=${diag.queryAllGranted} " +
                "oemAvailable=${diag.oemPermissionAvailable} oemGranted=${diag.oemPermissionGranted} " +
                "includeSystem=$includeSystem shown=${raw.size}"
        )
        raw to diag
    }

/**
 * packageName -> display name, using a single PackageManager pass. Uninstalled
 * apps keep their package name so a stale pick stays identifiable and editable.
 */
/** Clears the display-name cache; call on package add/remove broadcasts. */
fun invalidateAppNameCache() {
    appNameCache.set(null)
}

/**
 * Display names for package names, built ONCE on the IO dispatcher.
 *
 * v0.7.15 freeze fix: this used to be a plain function called inside
 * `remember(context) { appNameResolver(context) }` in composition, i.e. on
 * the main thread, walking `getInstalledApplications(0)` and calling
 * `getApplicationLabel` for every package — the route page and the Global
 * exclusions page froze while it ran. Callers now resolve it from a
 * LaunchedEffect and keep the lambda in state.
 */
suspend fun appNameResolver(context: Context): (String) -> String {
    val cached = appNameCache.get()
    if (cached != null) return { pkg -> cached[pkg] ?: pkg }
    val names = withContext(Dispatchers.IO) {
        val map = HashMap<String, String>()
        runCatching { context.packageManager.getInstalledApplications(0) }
            .getOrDefault(emptyList())
            .forEach { info ->
                val label = runCatching { context.packageManager.getApplicationLabel(info).toString() }
                    .getOrNull()?.takeIf { it.isNotBlank() }
                if (label != null && label != info.packageName) map[info.packageName] = label
            }
        appNameCache.set(map)
        map
    }
    return { pkg -> names[pkg] ?: pkg }
}

/** Installed apps for the picker. IO + icon decode happen off the main thread. */
suspend fun loadInstalledApps(context: Context, includeSystem: Boolean): List<AppEntry> {
    val (raw, _) = loadRaw(context, includeSystem)
    return raw.map { AppEntry(it.label, it.packageName, it.isSystem, it.icon?.asImageBitmap()) }
}

fun appListDiagnostics(context: Context): AppListDiagnostics =
    readDiagnostics(context, context.packageManager)

private fun readDiagnostics(context: Context, pm: PackageManager): AppListDiagnostics {
    val installed = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
    val system = installed.count { (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0 }
    val launcher = runCatching {
        pm.queryIntentActivities(
            android.content.Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_LAUNCHER),
            0
        ).map { it.activityInfo.packageName }.distinct().size
    }.getOrDefault(0)

    val queryAllGranted = runCatching {
        pm.checkPermission("android.permission.QUERY_ALL_PACKAGES", context.packageName) ==
            PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    val (oemAvailable, oemGranted) = runCatching {
        val info = pm.getPermissionInfo(OEM_INSTALLED_APPS, 0)
        val available = info.packageName == OEM_PERMISSION_OWNER
        val granted = context.checkSelfPermission(OEM_INSTALLED_APPS) == PackageManager.PERMISSION_GRANTED
        available to granted
    }.getOrDefault(false to false)

    return AppListDiagnostics(
        total = installed.size,
        user = installed.size - system,
        system = system,
        launcher = launcher,
        queryAllGranted = queryAllGranted,
        oemPermissionAvailable = oemAvailable,
        oemPermissionGranted = oemGranted
    )
}

/** True when this OEM supports requesting the installed-apps runtime permission. */
fun oemInstalledAppsPermission(context: Context): String? = runCatching {
    val info = context.packageManager.getPermissionInfo(OEM_INSTALLED_APPS, 0)
    if (info.packageName == OEM_PERMISSION_OWNER) OEM_INSTALLED_APPS else null
}.getOrNull()
