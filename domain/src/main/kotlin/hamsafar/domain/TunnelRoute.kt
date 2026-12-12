package hamsafar.domain

import kotlinx.serialization.Serializable

/**
 * Where a route sends traffic: a proxy profile, or the built-in DIRECT/BLOCK
 * pseudo-targets (no profile needed).
 */
@Serializable
enum class RouteKind { PROXY, DIRECT, BLOCK }

object RouteIds {
    const val DIRECT = "DIRECT"
    const val BLOCK = "BLOCK"

    /** Built-in catch-all route: takes everything the other routes did not claim. */
    const val DEFAULT = "@default"

    /** Owner id for the global-exclusion list (not a route). */
    const val GLOBAL = "@global"
}

/**
 * One include or exclude entry. Non-empty condition lists are AND-combined
 * inside the entry; entries are OR-combined (any entry matching is enough).
 *
 * `targets` holds normalized [IpTarget] specs (IP/CIDR + optional port).
 */
@Serializable
data class RouteEntry(
    val id: String,
    val enabled: Boolean = true,
    val apps: List<String> = emptyList(),
    val domains: List<String> = emptyList(),
    val targets: List<String> = emptyList(),
    val ports: List<String> = emptyList(),
    val protocols: Set<FlowInfo.Protocol> = emptySet()
) {
    /** Entry with no conditions matches every flow. */
    val isCatchAll: Boolean
        get() = apps.isEmpty() && domains.isEmpty() && targets.isEmpty() &&
            ports.isEmpty() && protocols.isEmpty()

    /** Apps-only entry: the whole app is excluded, usable for addDisallowedApplication. */
    val isAppOnly: Boolean
        get() = apps.isNotEmpty() && domains.isEmpty() && targets.isEmpty() &&
            ports.isEmpty() && protocols.isEmpty()
}

/**
 * One user-visible route: a name, the traffic it matches (include entries),
 * what it must never match (exclude entries) and where matching traffic goes
 * ([target] = proxy profile id, or [RouteIds.DIRECT] / [RouteIds.BLOCK]).
 *
 * Routes are evaluated in list order in list order; the first route whose include matches and
 * whose excludes do not wins. Multiple routes may share one proxy.
 *
 * [target] defaults to [id] so routes from the v0.3 model (id == proxy id)
 * and old JSON backups decode unchanged.
 */
@Serializable
data class TunnelRoute(
    val id: String,
    val kind: RouteKind,
    val includes: List<RouteEntry> = emptyList(),
    val excludes: List<RouteEntry> = emptyList(),
    val enabled: Boolean = true,
    val name: String = "",
    val target: String = id,

    /**
     * Full include: this route claims every flow except the ones another
     * route already claimed. Its own [includes] are ignored (everything is
     * included); its own [excludes] still carve holes in that claim. Used
     * by the built-in DEFAULT route so "everything else" has a named home
     * instead of falling through to the global default action.
     */
    val fullInclude: Boolean = false,

    /**
     * Optional fallback, tried when [target]'s proxy is unreachable or
     * deleted: another proxy id, or [RouteIds.DIRECT] / [RouteIds.BLOCK].
     * Empty means no fallback (the kill-switch/default rules apply).
     */
    val fallbackTarget: String = "",

    /**
     * Route isolation (v0.7.15): ids of other routes whose include rules this
     * route must NOT claim. A connection matching any of those routes'
     * includes is skipped by this route, so the same address/app never lives
     * in two routes at once. Live references: editing the excluded route's
     * includes changes this route's behaviour with no copy stored here.
     */
    val excludedRouteIds: Set<String> = emptySet()
) {
    val isPseudo: Boolean get() = kind != RouteKind.PROXY

    /** True when a non-empty fallback target is configured. */
    val hasFallback: Boolean get() = fallbackTarget.isNotBlank()

    /** Human label for the target when no proxy name is available. */
    val targetLabel: String
        get() = when (kind) {
            RouteKind.DIRECT -> RouteIds.DIRECT
            RouteKind.BLOCK -> RouteIds.BLOCK
            RouteKind.PROXY -> target
        }
}

/** Issues found while validating an entry; the UI maps these to strings. */
enum class EntryIssueField { DOMAIN, TARGET, PORT, APP }

data class EntryIssue(val field: EntryIssueField, val value: String)

object EntryValidator {

    fun validate(entry: RouteEntry): List<EntryIssue> {
        val issues = ArrayList<EntryIssue>()
        for (d in entry.domains) {
            if (!DomainMatcher.isValidPattern(d)) issues += EntryIssue(EntryIssueField.DOMAIN, d)
        }
        for (t in entry.targets) {
            if (IpTarget.parse(t) == null) issues += EntryIssue(EntryIssueField.TARGET, t)
        }
        for (p in entry.ports) {
            if (PortSpec.parseRange(p) == null) issues += EntryIssue(EntryIssueField.PORT, p)
        }
        for (a in entry.apps) {
            if (!PackageName.isValid(a)) issues += EntryIssue(EntryIssueField.APP, a)
        }
        return issues
    }

    /** Normalizes the parts that have a canonical form; invalid items dropped. */
    fun sanitize(entry: RouteEntry): RouteEntry = entry.copy(
        apps = entry.apps.map { it.trim() }.filter { PackageName.isValid(it) }.distinct(),
        domains = entry.domains.map { DomainMatcher.normalize(it) }
            .filter { DomainMatcher.isValidPattern(it) }.distinct(),
        targets = entry.targets.mapNotNull { IpTarget.normalize(it) }.distinct(),
        ports = entry.ports.mapNotNull { PortSpec.parseRange(it)?.let(PortSpec::format) }.distinct(),
        protocols = entry.protocols
    )
}

object PackageName {
    fun isValid(pkg: String): Boolean {
        val p = pkg.trim()
        if (p.length !in 3..255 || !p.contains('.')) return false
        return p.split('.').all { part ->
            part.isNotEmpty() && part.first().isLetter() &&
                part.all { it.isLetterOrDigit() || it == '_' }
        }
    }
}
