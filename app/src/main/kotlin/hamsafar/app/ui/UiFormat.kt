package hamsafar.app.ui

import hamsafar.domain.ProxyProfile
import hamsafar.domain.RuleEntry
import hamsafar.domain.TunnelRoute

/**
 * Pure presentation helpers, kept free of Android types so they can be
 * unit-tested on the JVM. Callers supply localized text where needed.
 */
object UiFormat {

    /**
     * Display name for a route: proxy name when known, the raw id as a
     * fallback. Returns null for DIRECT/BLOCK so the UI can use its own
     * (localized/untranslatable) label.
     */
    fun proxyName(route: TunnelRoute, proxies: List<ProxyProfile>): String? =
        proxies.firstOrNull { it.id == route.id }?.name

    /**
     * Compact one-line summary of an entry's conditions. [appsLabel] renders
     * the app-count suffix so the caller can localize it ("3 apps" / "۳ اپ").
     */
    fun entrySummary(entry: RuleEntry, appsLabel: (Int) -> String): String {
        if (entry.isCatchAll) return "*"
        val parts = mutableListOf<String>()
        if (entry.domains.isNotEmpty()) parts += entry.domains.joinToString(", ")
        if (entry.targets.isNotEmpty()) parts += entry.targets.joinToString(", ")
        if (entry.ports.isNotEmpty()) parts += entry.ports.joinToString(",", prefix = ":")
        if (entry.protocols.isNotEmpty()) parts += entry.protocols.joinToString("+") { it.name }
        if (entry.apps.isNotEmpty()) parts += appsLabel(entry.apps.size)
        return parts.joinToString(" · ")
    }
}
