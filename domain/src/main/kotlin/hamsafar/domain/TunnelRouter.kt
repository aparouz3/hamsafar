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

    /**
     * DNS-time probe (v0.7.14): could this entry claim [domain] for *some*
     * app on *some* port? The DNS query has no uid and no port, so app and
     * port conditions are wildcards here. IP-target conditions are not — a
     * fake IP would silently break an IP-based entry, so those never force a
     * fake answer (they keep working on the real IP).
     */
    fun couldClaimDomain(domain: String, protocol: FlowInfo.Protocol = FlowInfo.Protocol.TCP): Boolean {
        if (!entry.enabled) return false
        if (entry.targets.isNotEmpty()) return false
        if (entry.protocols.isNotEmpty() && protocol !in entry.protocols) return false
        if (entry.domains.isNotEmpty() &&
            entry.domains.none { DomainMatcher.matches(domain, it) }
        ) return false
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
    val poisonedDestination: Boolean = false,
    /**
     * v0.7.15 isolation: routes that matched this flow but were skipped
     * because their includes are carved out by another route they exclude.
     * Each label is "route:<skipped>:excluded-by-route:<owner>", logged by
     * the engine as `skipped=...`.
     */
    val skippedLabels: List<String> = emptyList()
)

/** One item that lives in the include rules of two routes (or route + global). */
data class Overlap(
    val kind: OverlapKind,
    val value: String,
    val routeIds: List<String>,
    val globalExclusion: Boolean
)

enum class OverlapKind { APP, DOMAIN, TARGET }

/** A pair of routes that exclude each other; items in both match neither. */
data class ExclusionCycle(val routeA: String, val routeB: String)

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
 *  d2. route isolation (v0.7.15): a route also skips a flow when the flow
 *     matches the include rules of any route it excludes (live reference,
 *     "excluded-by-route" in the log). fullInclude routes are carved out the
 *     same way, so everything an excluded route includes leaves the
 *     full-include route too. With autoIsolate on, every route implicitly
 *     excludes all routes above it (priority = list order).
 *  e. fullInclude routes are evaluated last, wherever they sit in the list:
 *     they claim every flow no specific route claimed (each route excludes
 *     the entries of all other routes from itself), minus their own excludes
 *  f. nothing matched -> default action
 */
class TunnelRouter(
    routes: List<TunnelRoute>,
    globalExclusions: List<RouteEntry> = emptyList(),
    private val defaultAction: RouteDecision = RouteDecision.Direct,
    private val isSinkhole: (String) -> Boolean = { false },
    /** The tunnel's own addresses (TUN + fake DNS); never routed. */
    private val ownAddresses: Set<String> = emptySet(),
    /** Implicit exclusion of every higher-priority route. See class doc d2. */
    private val autoIsolate: Boolean = false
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

    /**
     * v0.7.15 isolation. Priority order = evaluation order: specific routes in
     * list order, then full-include routes. Per route, the include entries of
     * the routes it excludes, each paired with its owner id for the log label.
     * Only enabled routes exist in [compiled], so an id pointing at a
     * disabled/deleted route carves nothing: isolation follows the live
     * reference, never a copied list.
     */
    private val priorityOrder: List<CompiledRoute> = specificRoutes + fullIncludeRoutes
    private val byRouteId: Map<String, CompiledRoute> = compiled.associateBy { it.route.id }

    private val excludedIncludes: Map<String, List<Pair<String, CompiledRouteEntry>>> =
        priorityOrder.associate { c ->
            val above = if (autoIsolate) {
                priorityOrder.takeWhile { it !== c }.map { it.route.id }.toSet()
            } else {
                emptySet()
            }
            val ids = (c.route.excludedRouteIds + above) - c.route.id
            c.route.id to ids.mapNotNull { id -> byRouteId[id] }
                .flatMap { owner -> owner.includes.map { owner.route.id to it } }
        }

    /** "route:<skipped>:excluded-by-route:<owner>", the engine's log label. */
    private fun skipLabel(c: CompiledRoute, ownerId: String): String {
        val skippedName = c.route.name.ifBlank { c.route.id }
        val owner = byRouteId[ownerId]?.route
        val ownerName = owner?.name?.ifBlank { ownerId } ?: ownerId
        return "route:$skippedName:excluded-by-route:$ownerName"
    }

    fun route(flow: FlowInfo): RouteDecision = explain(flow).decision

    /**
     * True when this flow's route could change if its TLS SNI were known.
     *
     * v0.7.14: an SNI wait is pointless when the decision is already final.
     * Since routing is first-match over non-domain conditions, a flow that
     * matched a route's app/IP/port conditions can only change its outcome
     * through a domain entry of *that same* route (global exclusions can, but
     * a matched route already outranks nothing above it). An app-only include
     * (E2) therefore dials immediately instead of burning 1.5 s per flow.
     */
    fun needsSni(flow: FlowInfo): Boolean {
        if (flow.domain != null) return false
        val poisoned = isSinkhole(flow.dstIp)
        val matched = explain(flow)
        if (matched.routeId != null) {
            val c = compiled.firstOrNull { it.route.id == matched.routeId }
            if (c != null) {
                val routeHasDomainRule =
                    c.includes.any { it.entry.domains.isNotEmpty() } ||
                        c.excludes.any { it.entry.domains.isNotEmpty() }
                if (!routeHasDomainRule) return false
                // Domain-scoped conditions exist only in the route that
                // already matched: the SNI can still change this flow.
                return c.includes.any { e ->
                    e.entry.domains.isNotEmpty() && e.withoutDomain(flow, poisoned)
                } || c.excludes.any { e ->
                    e.entry.domains.isNotEmpty() && e.withoutDomain(flow, poisoned)
                }
            }
        }
        return compiled.any { c ->
            c.includes.any { e ->
                e.entry.domains.isNotEmpty() && e.withoutDomain(flow, poisoned)
            } || c.excludes.any { e ->
                e.entry.domains.isNotEmpty() && e.withoutDomain(flow, poisoned)
            }
        }
    }

    /**
     * ROUTED-mode DNS decision (v0.7.14): should this name get a fake IP?
     *
     * A DNS query has no uid, so any proxy route that *could* claim the name
     * for some app — app-only includes, full-include routes, keyword/suffix
     * entries — makes a real answer unsafe: the flow would be dialed to a real
     * IP and lose its domain (E2/E3). Only names no proxy can ever claim are
     * answered for real: an explicit global domain exclusion, or when no proxy
     * route exists/applies and the default action is not Proxy.
     */
    fun needsFakeIp(name: String, ip: String): Boolean {
        val domain = name.lowercase().trimEnd('.')
        if (domain.isEmpty()) return false
        // A global domain exclusion is checked before every route, so a real
        // answer is safe even for app-only proxies.
        if (globals.any { g ->
                g.entry.domains.isNotEmpty() && g.entry.domains.any { DomainMatcher.matches(domain, it) }
            }
        ) {
            return false
        }
        val proxyCouldApply = compiled.any { c ->
            c.route.kind == RouteKind.PROXY && when {
                c.route.fullInclude -> true
                else -> c.includes.any { e -> e.couldClaimDomain(domain) }
            }
        }
        if (proxyCouldApply) return true
        return defaultAction is RouteDecision.Proxy
    }

    fun explain(flow: FlowInfo): RouteExplanation {
        // The tunnel's own addresses are handled inside the engine; they must
        // never be matched by LAN-bypass or any other rule (E4).
        if (flow.dstIp in ownAddresses) {
            return RouteExplanation(
                decision = RouteDecision.Direct,
                matchedEntryId = "tunnel-own-address",
                poisonedDestination = false
            )
        }
        // Sinkhole destinations bypass every IP-based condition; only app and
        // domain rules may decide them, and they are dialed by name.
        val poisoned = isSinkhole(flow.dstIp)
        fun hit(e: CompiledRouteEntry) = e.matches(flow, poisoned)
        val skipped = ArrayList<String>()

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
            // Isolation: another route this one excludes owns this flow, so
            // this route must not claim it. Live: that route's include list is
            // read from the same compiled data, nothing is copied.
            val owner = excludedIncludes[c.route.id]?.firstOrNull { (_, e) -> hit(e) }?.first
            if (owner != null) {
                skipped += skipLabel(c, owner)
                continue
            }
            return RouteExplanation(
                decision = decisionFor(c.route),
                routeId = c.route.id,
                matchedEntryId = include.entry.id,
                poisonedDestination = poisoned,
                skippedLabels = skipped.toList()
            )
        }
        for (c in fullIncludeRoutes) {
            // Everything is included unless another route claimed it (pass
            // above found nothing) or this route's own excludes carve it out.
            if (c.excludes.any { hit(it) }) continue
            // Full-include interplay: excluding B carves everything B
            // includes out of this route too (same mechanism as above).
            val owner = excludedIncludes[c.route.id]?.firstOrNull { (_, e) -> hit(e) }?.first
            if (owner != null) {
                skipped += skipLabel(c, owner)
                continue
            }
            return RouteExplanation(
                decision = decisionFor(c.route),
                routeId = c.route.id,
                poisonedDestination = poisoned,
                skippedLabels = skipped.toList()
            )
        }
        return RouteExplanation(
            defaultAction,
            poisonedDestination = poisoned,
            skippedLabels = skipped.toList()
        )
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

    /**
     * v0.7.15: pairs of routes excluding each other. Evaluation never
     * recurses (the excluded route's *includes* are checked directly), so a
     * cycle terminates; items present in both routes are claimed by neither
     * and fall to the next match or the default action. The UI shows this.
     */
    fun exclusionCycles(): List<ExclusionCycle> {
        val out = ArrayList<ExclusionCycle>()
        val seen = HashSet<String>()
        for (c in priorityOrder) {
            for (otherId in c.route.excludedRouteIds) {
                if (otherId == c.route.id) continue
                val other = byRouteId[otherId] ?: continue
                if (c.route.id !in other.route.excludedRouteIds) continue
                val key = listOf(c.route.id, otherId).sorted().joinToString("|")
                if (seen.add(key)) out += ExclusionCycle(c.route.id, otherId)
            }
        }
        return out
    }

    /**
     * v0.7.15: every domain pattern / IP target / app that appears in the
     * include rules of two or more routes, plus items that also appear in
     * the global exclusions. Values are normalized (domains lowercased) so
     * the same item in different cases counts once.
     */
    fun overlaps(): List<Overlap> {
        val apps = LinkedHashMap<String, MutableSet<String>>()
        val domains = LinkedHashMap<String, MutableSet<String>>()
        val targets = LinkedHashMap<String, MutableSet<String>>()
        for (c in compiled) {
            for (e in c.includes) {
                for (a in e.entry.apps) apps.getOrPut(a.trim()) { LinkedHashSet() } += c.route.id
                for (d in e.entry.domains) {
                    val n = DomainMatcher.normalize(d)
                    if (n.isNotEmpty()) domains.getOrPut(n) { LinkedHashSet() } += c.route.id
                }
                for (t in e.entry.targets) {
                    val n = t.trim()
                    if (n.isNotEmpty()) targets.getOrPut(n) { LinkedHashSet() } += c.route.id
                }
            }
        }
        val gApps = globals.flatMap { it.entry.apps }.toSet()
        val gDomains = globals.flatMap { it.entry.domains }
            .map { DomainMatcher.normalize(it) }.toSet()
        val gTargets = globals.flatMap { it.entry.targets }.map { it.trim() }.toSet()
        val out = ArrayList<Overlap>()
        for ((v, ids) in apps) {
            if (ids.size >= 2 || v in gApps) out += Overlap(OverlapKind.APP, v, ids.toList(), v in gApps)
        }
        for ((v, ids) in domains) {
            if (ids.size >= 2 || v in gDomains) {
                out += Overlap(OverlapKind.DOMAIN, v, ids.toList(), v in gDomains)
            }
        }
        for ((v, ids) in targets) {
            if (ids.size >= 2 || v in gTargets) {
                out += Overlap(OverlapKind.TARGET, v, ids.toList(), v in gTargets)
            }
        }
        return out.sortedWith(compareBy({ it.kind.name }, { it.value }))
    }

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
        if (flow.dstIp in ownAddresses) {
            out += "result: tunnel own-address -> internal (no route applies)"
            return out
        }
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
