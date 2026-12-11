package hamsafar.domain

/**
 * One compiled entry: conditions parsed once so [matches] stays allocation
 * light on the per-flow path.
 */
class CompiledRuleEntry(val entry: RuleEntry) {

    private val targets: List<IpTarget> = entry.targets.mapNotNull { IpTarget.parse(it) }
    private val ports: PortSet? =
        if (entry.ports.isEmpty()) null else PortSet.parse(entry.ports)

    fun matches(flow: FlowInfo): Boolean {
        if (!entry.enabled) return false
        if (entry.protocols.isNotEmpty() && flow.protocol !in entry.protocols) return false
        if (entry.apps.isNotEmpty() &&
            (flow.packageName == null || flow.packageName !in entry.apps)
        ) return false
        if (entry.domains.isNotEmpty()) {
            val domain = flow.domain ?: return false
            if (entry.domains.none { DomainMatcher.matches(domain, it) }) return false
        }
        if (entry.targets.isNotEmpty()) {
            if (targets.isEmpty()) return false
            if (targets.none { it.matches(flow.dstIp, flow.dstPort) }) return false
        }
        if (ports != null && !ports.contains(flow.dstPort)) return false
        return true
    }
}

/**
 * Where a decision came from. The service logs this per flow so the user can
 * see *why* a connection went through a given route.
 */
data class RouteExplanation(
    val decision: RouteDecision,
    val routeId: String? = null,
    val matchedEntryId: String? = null,
    val globalExclusion: Boolean = false
)

enum class OverviewScope { GLOBAL, INCLUDE, EXCLUDE, DEFAULT }

data class OverviewRow(
    val scope: OverviewScope,
    val routeId: String?,
    val entry: RuleEntry?
)

/**
 * The evaluation order, in one place:
 *
 *  0. global exclusions -> DIRECT, no route consulted
 *  a. routes in list order; first route that matches wins
 *  b. a route matches iff an include matches AND no exclude matches
 *  c. excluded matches skip the route and evaluation continues
 *  d. exclude beats include inside the same route
 *  e. nothing matched -> default action
 */
class TunnelRouter(
    routes: List<TunnelRoute>,
    globalExclusions: List<RuleEntry> = emptyList(),
    private val defaultAction: RouteDecision = RouteDecision.Direct
) {

    private class CompiledRoute(
        val route: TunnelRoute,
        val includes: List<CompiledRuleEntry>,
        val excludes: List<CompiledRuleEntry>
    )

    private val globals: List<CompiledRuleEntry> = globalExclusions.map { CompiledRuleEntry(it) }
    private val compiled: List<CompiledRoute> = routes.map { route ->
        CompiledRoute(
            route = route,
            includes = route.includes.map { CompiledRuleEntry(it) },
            excludes = route.excludes.map { CompiledRuleEntry(it) }
        )
    }

    fun route(flow: FlowInfo): RouteDecision = explain(flow).decision

    fun explain(flow: FlowInfo): RouteExplanation {
        globals.firstOrNull { it.matches(flow) }?.let { hit ->
            return RouteExplanation(
                decision = RouteDecision.Direct,
                matchedEntryId = hit.entry.id,
                globalExclusion = true
            )
        }
        for (c in compiled) {
            val include = c.includes.firstOrNull { it.matches(flow) } ?: continue
            if (c.excludes.any { it.matches(flow) }) continue
            return RouteExplanation(decisionFor(c.route), c.route.id, include.entry.id)
        }
        return RouteExplanation(defaultAction)
    }

    private fun decisionFor(route: TunnelRoute): RouteDecision = when (route.kind) {
        RouteKind.PROXY -> RouteDecision.Proxy(route.id)
        RouteKind.DIRECT -> RouteDecision.Direct
        RouteKind.BLOCK -> RouteDecision.Block
    }

    /**
     * Include entries fully covered by an earlier route, i.e. unreachable.
     * Conservative on purpose: an earlier entry only counts as covering when
     * its conditions are a superset of this entry's, so no false warnings.
     */
    fun shadowedIncludeIds(): Set<String> {
        val out = HashSet<String>()
        for (i in compiled.indices) {
            if (compiled[i].route.kind != RouteKind.PROXY) continue
            val higher = compiled.take(i).flatMap { c -> c.includes.map { it.entry } }
            if (higher.isEmpty()) continue
            for (c in compiled[i].includes) {
                if (higher.any { covers(it, c.entry) }) out += c.entry.id
            }
        }
        return out
    }

    /** Read-only overview in evaluation order; debugging aid in the UI. */
    fun overview(): List<OverviewRow> {
        val rows = ArrayList<OverviewRow>()
        for (g in globals) rows += OverviewRow(OverviewScope.GLOBAL, null, g.entry)
        for (c in compiled) {
            for (e in c.includes) rows += OverviewRow(OverviewScope.INCLUDE, c.route.id, e.entry)
            for (e in c.excludes) rows += OverviewRow(OverviewScope.EXCLUDE, c.route.id, e.entry)
        }
        rows += OverviewRow(OverviewScope.DEFAULT, null, null)
        return rows
    }

    /** Apps excluded from the tunnel entirely (apps-only global entries). */
    fun disallowedPackages(): Set<String> =
        globals.asSequence().filter { it.entry.isAppOnly }
            .flatMap { it.entry.apps.asSequence() }.toSet()

    private fun covers(outer: RuleEntry, inner: RuleEntry): Boolean {
        if (!outer.enabled || !inner.enabled) return false
        if (sameConditions(outer, inner)) return true
        if (outer.isCatchAll) return true
        if (outer.apps.isEmpty()) return false
        if (outer.domains.isNotEmpty() || outer.targets.isNotEmpty() || outer.ports.isNotEmpty()) return false
        if (outer.protocols.isNotEmpty() && outer.protocols.size > inner.protocols.size) return false
        if (outer.protocols.isNotEmpty() && !inner.protocols.containsAll(outer.protocols)) return false
        return inner.apps.containsAll(outer.apps)
    }

    private fun sameConditions(a: RuleEntry, b: RuleEntry): Boolean =
        a.apps.toSet() == b.apps.toSet() &&
            a.domains.map { DomainMatcher.normalize(it) }.toSet() ==
            b.domains.map { DomainMatcher.normalize(it) }.toSet() &&
            a.targets.map { IpTarget.normalize(it) ?: it }.toSet() ==
            b.targets.map { IpTarget.normalize(it) ?: it }.toSet() &&
            a.ports.map { PortSpec.parseRange(it)?.let(PortSpec::format) ?: it }.toSet() ==
            b.ports.map { PortSpec.parseRange(it)?.let(PortSpec::format) ?: it }.toSet() &&
            a.protocols == b.protocols
}
