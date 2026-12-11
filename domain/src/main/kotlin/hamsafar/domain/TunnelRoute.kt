package hamsafar.domain

import kotlinx.serialization.Serializable

/**
 * A route is the unit that owns rules. PROXY routes wrap a proxy profile;
 * DIRECT and BLOCK are built-in pseudo-proxies with the same editor so the
 * user can express "this app goes direct" / "block this domain".
 */
@Serializable
enum class RouteKind { PROXY, DIRECT, BLOCK }

object RouteIds {
    const val DIRECT = "DIRECT"
    const val BLOCK = "BLOCK"

    /** Owner id for the global-exclusion list (not a route). */
    const val GLOBAL = "@global"
}

/**
 * One include or exclude rule. Non-empty condition lists are AND-combined
 * inside the entry; entries are OR-combined (any entry matching is enough).
 *
 * `targets` holds normalized [IpTarget] specs (IP/CIDR + optional port).
 */
@Serializable
data class RuleEntry(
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

@Serializable
data class TunnelRoute(
    val id: String,
    val kind: RouteKind,
    val includes: List<RuleEntry> = emptyList(),
    val excludes: List<RuleEntry> = emptyList(),
    val enabled: Boolean = true
) {
    val isPseudo: Boolean get() = kind != RouteKind.PROXY
}

/** Issues found while validating an entry; the UI maps these to strings. */
enum class EntryIssueField { DOMAIN, TARGET, PORT, APP }

data class EntryIssue(val field: EntryIssueField, val value: String)

object EntryValidator {

    fun validate(entry: RuleEntry): List<EntryIssue> {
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
    fun sanitize(entry: RuleEntry): RuleEntry = entry.copy(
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
