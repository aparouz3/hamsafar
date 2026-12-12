package hamsafar.domain

/**
 * One compiled entry: conditions parsed once so [matches] stays allocation
 * light on the per-flow path.
 */
class CompiledRouteEntry(val entry: RouteEntry) {

    private val targets: List<IpTarget> = entry.targets.mapNotNull { IpTarget.parse(it) }
    private val ports: PortSet? =
        if (entry.ports.isEmpty()) null else PortSet.parse(entry.ports)

    /**
     * [ignoreIpRules] is set for flows whose destination is a suspected DNS
     * sinkhole: such addresses must never be matched by IP-based conditions
     * (LAN bypass, per-IP include/exclude) — those rules exist for real LAN
     * peers, and the sinkhole IP lives inside 10.0.0.0/8 by accident.
     * App-only and domain-only conditions still apply.
     */
    fun matches(flow: FlowInfo, ignoreIpRules: Boolean = false): Boolean {
        if (entry.domains.isNotEmpty()) {
            val domain = flow.domain ?: return false
            if (entry.domains.none { DomainMatcher.matches(domain, it) }) return false
        }
        return withoutDomain(flow, ignoreIpRules)
    }

    /**
     * Every condition except the domain list. Used by [TunnelRouter.needsSni]
     * to decide whether learning the SNI could change this flow's route.
     */
    fun withoutDomain(flow: FlowInfo, ignoreIpRules: Boolean = false): Boolean {
        if (!entry.enabled) return false
        if (ignoreIpRules && entry.targets.isNotEmpty()) return false
        if (entry.protocols.isNotEmpty() && flow.protocol !in entry.protocols) return false
        if (entry.apps.isNotEmpty() &&
            (flow.packageName == null || flow.packageName !in entry.apps)
        ) return false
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
    val globalExclusion: Boolean = false,
    /** Destination was a suspected sinkhole; only app/domain rules applied. */
    val poisonedDestination: Boolean = false
)

enum class OverviewScope { GLOBAL, INCLUDE, EXCLUDE, FULL, DEFAULT }

data class OverviewRow(
    val scope: OverviewScope,
    val routeId: String?,
    val entry: RouteEntry?
)

/**
 * The evaluation order, in one place:
 *
 *  0. global exclusions -> DIRECT, no route consulted
 *  a. specific routes in list order; first route that matches wins
 *  b. a route matches iff an include matches AND no exclude matches
 *  c. excluded matches skip the route and evaluation continues
 *  d. exclude beats include inside the same route
 *  e. fullInclude routes are evaluated last, wherever they sit in the list:
 *     they claim every flow no specific route claimed (each route excludes
 *     the entries of all other routes from itself), minus their own excludes
 *  f. nothing matched -> default action
 */
class TunnelRouter(
    routes: List<TunnelRoute>,
    globalExclusions: List<RouteEntry> = emptyList(),
    private val defaultAction: RouteDecision = RouteDecision.Direct,
    private val isSinkhole: (String) -> Boolean = { false }
) {

    private class CompiledRoute(
        val route: TunnelRoute,
        val includes: List<CompiledRouteEntry>,
        val excludes: List<CompiledRouteEntry>
    )

    private val globals: List<CompiledRouteEntry> = globalExclusions.map { CompiledRouteEntry(it) }
    private val compiled: List<CompiledRoute> = routes.filter { it.enabled }.map { route ->
        CompiledRoute(
            route = route,
            includes = route.includes.map { CompiledRouteEntry(it) },
            excludes = route.excludes.map { CompiledRouteEntry(it) }
        )
    }
    private val specificRoutes: List<CompiledRoute> = compiled.filter { !it.route.fullInclude }
    private val fullIncludeRoutes: List<CompiledRoute> = compiled.filter { it.route.fullInclude }

    fun route(flow: FlowInfo): RouteDecision = explain(flow).decision

    /**
     * True when this flow's route could change if its TLS SNI were known:
     * some enabled include entry is domain-scoped and every other condition
     * already matches. The engine uses this to decide whether to read the
     * ClientHello before dialing (real-IP destinations have no fake-map name).
     */
    fun needsSni(flow: FlowInfo): Boolean {
        if (flow.domain != null) return false
        val poisoned = isSinkhole(flow.dstIp)
        return compiled.any { c ->
            c.includes.any { e ->
                e.entry.domains.isNotEmpty() && e.withoutDomain(flow, poisoned)
            }
        }
    }

    fun explain(flow: FlowInfo): RouteExplanation {
        // Sinkhole destinations bypass every IP-based condition; only app and
        // domain rules may decide them, and they are dialed by name.
        val poisoned = isSinkhole(flow.dstIp)
        fun hit(e: CompiledRouteEntry) = e.matches(flow, poisoned)

        globals.firstOrNull { hit(it) }?.let { g ->
            return RouteExplanation(
                decision = RouteDecision.Direct,
                matchedEntryId = g.entry.id,
                globalExclusion = true,
                poisonedDestination = poisoned
            )
        }
        for (c in specificRoutes) {
            val include = c.includes.firstOrNull { hit(it) } ?: continue
            if (c.excludes.any { hit(it) }) continue
            return RouteExplanation(
                decision = decisionFor(c.route),
                routeId = c.route.id,
                matchedEntryId = include.entry.id,
                poisonedDestination = poisoned
            )
        }
        for (c in fullIncludeRoutes) {
            // Everything is included unless another route claimed it (pass
            // above found nothing) or this route's own excludes carve it out.
            if (c.excludes.any { hit(it) }) continue
            return RouteExplanation(
                decision = decisionFor(c.route),
                routeId = c.route.id,
                poisonedDestination = poisoned
            )
        }
        return RouteExplanation(defaultAction, poisonedDestination = poisoned)
    }

    private fun decisionFor(route: TunnelRoute): RouteDecision = when (route.kind) {
        RouteKind.PROXY -> RouteDecision.Proxy(
            profileId = route.target,
            fallbackProfileId = route.fallbackTarget.takeIf { it.isNotBlank() && it != route.target }
        )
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
        for (i in specificRoutes.indices) {
            val higher = specificRoutes.take(i).flatMap { c -> c.includes.map { it.entry } }
            if (higher.isEmpty()) continue
            for (c in specificRoutes[i].includes) {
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
            if (c.route.fullInclude) {
                rows += OverviewRow(OverviewScope.FULL, c.route.id, null)
            } else {
                for (e in c.includes) rows += OverviewRow(OverviewScope.INCLUDE, c.route.id, e.entry)
            }
            for (e in c.excludes) rows += OverviewRow(OverviewScope.EXCLUDE, c.route.id, e.entry)
        }
        rows += OverviewRow(OverviewScope.DEFAULT, null, null)
        return rows
    }

    /** Apps excluded from the tunnel entirely (apps-only global entries). */
    fun disallowedPackages(): Set<String> =
        globals.asSequence().filter { it.entry.isAppOnly }
            .flatMap { it.entry.apps.asSequence() }.toSet()

    /** Human label for the `matched=` log field: real route/entry or default. */
    fun matchedLabel(e: RouteExplanation): String = when {
        e.globalExclusion -> "global-exclude:${e.matchedEntryId ?: "?"}"
        e.routeId != null && e.matchedEntryId != null ->
            "route:${routeName(e.routeId)}:entry:${e.matchedEntryId}"
        e.routeId != null -> "route:${routeName(e.routeId)}:full-include"
        else -> "default-action"
    }

    private fun routeName(id: String): String =
        compiled.firstOrNull { it.route.id == id }?.route?.name ?: id

    /**
     * Full per-entry evaluation for one flow, used by the "Explain" action in
     * the log viewer. Shows, in evaluation order, every condition that was
     * checked and why it did or did not match.
     */
    fun explainDetailed(flow: FlowInfo): List<String> {
        val poisoned = isSinkhole(flow.dstIp)
        val out = ArrayList<String>()
        out += "explain uid=${flow.packageName ?: "-"} dst=${flow.dstIp}:${flow.dstPort} " +
            "proto=${flow.protocol} domain=${flow.domain ?: "-"} sinkhole=$poisoned"
        globals.forEachIndexed { i, g ->
            val m = g.matches(flow, poisoned)
            out += "global[$i] entry=${g.entry.id} -> ${if (m) "MATCH (direct)" else reason(g, flow, poisoned)}"
        }
        for (c in specificRoutes) {
            c.includes.forEachIndexed { i, e ->
                val m = e.matches(flow, poisoned)
                out += "route '${c.route.name}' include[$i] entry=${e.entry.id} -> ${if (m) "MATCH" else reason(e, flow, poisoned)}"
            }
            c.excludes.forEachIndexed { i, e ->
                val m = e.matches(flow, poisoned)
                out += "route '${c.route.name}' exclude[$i] entry=${e.entry.id} -> ${if (m) "MATCH (would carve this route out)" else reason(e, flow, poisoned)}"
            }
            val inc = c.includes.any { it.matches(flow, poisoned) }
            val exc = c.excludes.any { it.matches(flow, poisoned) }
            out += "route '${c.route.name}' -> ${if (inc && !exc) "SELECTED" else if (!inc) "skipped (no include matched)" else "skipped (excluded)"}"
        }
        for (c in fullIncludeRoutes) {
            val exc = c.excludes.any { it.matches(flow, poisoned) }
            out += "route '${c.route.name}' (full-include) -> ${if (exc) "skipped (excluded)" else "SELECTED (nothing earlier matched)"}"
        }
        out += "result: ${matchedLabel(explain(flow))}"
        return out
    }

    private fun reason(e: CompiledRouteEntry, flow: FlowInfo, poisoned: Boolean): String {
        val en = e.entry
        if (!en.enabled) return "no (entry disabled)"
        if (en.protocols.isNotEmpty() && flow.protocol !in en.protocols) {
            return "no (protocol ${flow.protocol} not in ${en.protocols})"
        }
        if (en.apps.isNotEmpty() && (flow.packageName == null || flow.packageName !in en.apps)) {
            return "no (app ${flow.packageName ?: "unknown"} not in ${en.apps})"
        }
        if (poisoned && en.targets.isNotEmpty()) return "no (sinkhole destination: IP rules ignored)"
        if (en.targets.isNotEmpty() && !e.withoutDomain(flow, poisoned)) {
            return "no (ip:port not in ${en.targets})"
        }
        if (en.ports.isNotEmpty() && !e.withoutDomain(flow, poisoned)) {
            return "no (port ${flow.dstPort} not in ${en.ports})"
        }
        if (en.domains.isNotEmpty()) {
            val d = flow.domain
                ?: return "no (domain unknown; entry needs one of ${en.domains})"
            if (en.domains.none { DomainMatcher.matches(d, it) }) {
                return "no (domain $d not in ${en.domains})"
            }
        }
        return "yes"
    }

    private fun covers(outer: RouteEntry, inner: RouteEntry): Boolean {
        if (!outer.enabled || !inner.enabled) return false
        if (sameConditions(outer, inner)) return true
        if (outer.isCatchAll) return true
        if (outer.apps.isEmpty() || inner.apps.isEmpty()) return false
        if (outer.domains.isNotEmpty() || outer.targets.isNotEmpty() || outer.ports.isNotEmpty()) return false
        if (outer.protocols.isNotEmpty() && !outer.protocols.containsAll(inner.protocols)) return false
        return outer.apps.containsAll(inner.apps)
    }

    private fun sameConditions(a: RouteEntry, b: RouteEntry): Boolean =
        a.apps.toSet() == b.apps.toSet() &&
            a.domains.map { DomainMatcher.normalize(it) }.toSet() ==
            b.domains.map { DomainMatcher.normalize(it) }.toSet() &&
            a.targets.map { IpTarget.normalize(it) ?: it }.toSet() ==
            b.targets.map { IpTarget.normalize(it) ?: it }.toSet() &&
            a.ports.map { PortSpec.parseRange(it)?.let(PortSpec::format) ?: it }.toSet() ==
            b.ports.map { PortSpec.parseRange(it)?.let(PortSpec::format) ?: it }.toSet() &&
            a.protocols == b.protocols
}
