package hamsafar.app.ui

import hamsafar.domain.ProxyProfile
import hamsafar.domain.RouteDecision
import hamsafar.domain.RoutingRule

/**
 * Pure presentation helpers, kept free of Android types so they can be
 * unit-tested on the JVM. Callers supply localized text where needed.
 */
object UiFormat {

    /**
     * Display name for a rule action: proxy name when the id is known,
     * the raw id as a fallback. Returns null for DIRECT/BLOCK so the UI
     * can use its own (localized/untranslatable) label.
     */
    fun proxyActionLabel(action: RouteDecision, proxies: List<ProxyProfile>): String? =
        when (action) {
            is RouteDecision.Proxy ->
                proxies.firstOrNull { it.id == action.profileId }?.name ?: action.profileId
            else -> null
        }

    /**
     * Compact one-line summary of a rule's conditions, in match-priority
     * order. [appsLabel] renders the app-count suffix so the caller can
     * localize it ("3 apps" / "۳ اپ").
     */
    fun ruleSummary(rule: RoutingRule, appsLabel: (Int) -> String): String {
        val parts = mutableListOf<String>()
        if (rule.domains.isNotEmpty()) parts += rule.domains.joinToString(", ")
        if (rule.ipCidrs.isNotEmpty()) parts += rule.ipCidrs.joinToString(", ")
        if (rule.ports.isNotEmpty()) parts += ":" + rule.ports.joinToString(",")
        if (rule.protocols.isNotEmpty()) parts += rule.protocols.joinToString("+") { it.name }
        if (rule.apps.isNotEmpty()) parts += appsLabel(rule.apps.size)
        return parts.joinToString(" · ")
    }
}
