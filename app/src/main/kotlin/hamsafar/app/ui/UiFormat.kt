package hamsafar.app.ui

import hamsafar.domain.ProxyProfile
import hamsafar.domain.RouteEntry
import hamsafar.domain.TunnelRoute

/**
 * Pure presentation helpers, kept free of Android types so they can be
 * unit-tested on the JVM. Callers supply localized text where needed.
 */
object UiFormat {

    /**
     * Display name for a route: its own name when the user set one, else the
     * name of the proxy it sends to. Returns null for DIRECT/BLOCK so the UI
     * can use its own (localized/untranslatable) label.
     */
    fun routeTitle(route: TunnelRoute, proxies: List<ProxyProfile>): String? = when {
        route.name.isNotBlank() -> route.name
        route.kind == hamsafar.domain.RouteKind.PROXY ->
            proxies.firstOrNull { it.id == route.target }?.name
        else -> null
    }

    /**
     * Compact one-line summary of an entry's conditions. Selected packages
     * are resolved to display names with [appName] (falling back to the
     * package name when the app is no longer installed); [moreLabel] renders
     * the "+N" overflow so the caller can localize it.
     */
    fun entrySummary(
        entry: RouteEntry,
        appName: (String) -> String,
        maxApps: Int = 3,
        moreLabel: (String, Int) -> String = { head, n -> "$head +$n" }
    ): String {
        if (entry.isCatchAll) return "*"
        val parts = mutableListOf<String>()
        if (entry.domains.isNotEmpty()) parts += entry.domains.joinToString(", ")
        if (entry.targets.isNotEmpty()) parts += entry.targets.joinToString(", ")
        if (entry.ports.isNotEmpty()) parts += entry.ports.joinToString(",", prefix = ":")
        if (entry.protocols.isNotEmpty()) parts += entry.protocols.joinToString("+") { it.name }
        if (entry.apps.isNotEmpty()) {
            val names = entry.apps.map(appName)
            val shown = names.take(maxApps)
            val head = shown.joinToString(", ")
            parts += if (names.size > shown.size) moreLabel(head, names.size - shown.size) else head
        }
        return parts.joinToString(" · ")
    }

    /** Names of an entry's apps for the editor's confirm button: display names first. */
    fun appNames(entry: RouteEntry, appName: (String) -> String): List<String> =
        entry.apps.map(appName)
}
