package hamsafar.engine

import hamsafar.domain.AppSettings
import hamsafar.domain.FlowInfo
import hamsafar.domain.LanBypass
import hamsafar.domain.ProxyProfile
import hamsafar.domain.RouteDecision
import hamsafar.domain.RouteExplanation
import hamsafar.domain.RouteEntry
import hamsafar.domain.TunnelRoute
import hamsafar.domain.TunnelRouter

/**
 * Immutable snapshot of everything the data plane needs to route a flow.
 * Rebuilt whenever routes, proxies, exclusions or settings change; the
 * host keeps the latest one in an `@Volatile` field.
 *
 * [ownAddresses] are the tunnel's own A/DNS addresses: always exempt from
 * LAN-bypass style rules. Android passes 192.0.2.1/192.0.2.2; Windows
 * passes whatever free /24 it picked for the adapter.
 */
class RoutingSnapshot(
    val routes: List<TunnelRoute>,
    val proxies: Map<String, ProxyProfile>,
    val globalExclusions: List<RouteEntry>,
    val settings: AppSettings,
    ownAddresses: Set<String> = emptySet()
) {
    /** Parsed suspect sinkhole ranges from settings (default 10.10.34.0/24). */
    private val sinkhole = settings.suspectSinkholes()

    private val router = TunnelRouter(
        routes,
        globalExclusions + if (settings.lanBypass) LanBypass.entries() else emptyList(),
        settings.defaultAction(),
        isSinkhole = sinkhole::isSuspect,
        ownAddresses = ownAddresses,
        autoIsolate = settings.autoIsolate
    )

    fun router(): TunnelRouter = router

    /**
     * Packages that must never enter the tunnel: app-only global exclusions
     * plus any proxy's declared [ProxyProfile.providerApp].
     */
    fun disallowedPackages(): Set<String> =
        router.disallowedPackages() +
            proxies.values.mapNotNull { it.providerApp?.takeIf(String::isNotBlank) }

    /** True when [ip] is inside a configured DNS-poisoning sinkhole range. */
    fun isSinkhole(ip: String): Boolean = sinkhole.isSuspect(ip)

    /** Sinkhole IPv4 embedded in an IPv6 answer (AAAA poisoning). */
    fun isSinkholeV6(ip: String): Boolean = sinkhole.isSuspectV6(ip)

    /**
     * True when learning a flow's SNI could change its route (a domain-scoped
     * include is in play). Real-IP destinations carry no fake-map name, so the
     * engine must sniff the ClientHello before deciding.
     */
    fun needsSni(flow: FlowInfo): Boolean = router.needsSni(flow)

    /**
     * First enabled proxy in the list; the poisoned-DNS fallback target when
     * the route says DIRECT but the destination is a dead sinkhole.
     */
    fun firstEnabledProxy(): ProxyProfile? = proxies.values.firstOrNull { it.enabled }

    fun proxy(id: String): ProxyProfile? = proxies[id]?.takeIf { it.enabled }

    /** Routes one flow. [domain] is the fake-DNS name when dst is in the pool. */
    fun route(flow: FlowInfo): RouteDecision = resolve(router.route(flow))

    /** Same routing decision plus the route/entry that produced it, for logs. */
    fun explain(flow: FlowInfo): RouteExplanation {
        val explanation = router.explain(flow)
        return explanation.copy(decision = resolve(explanation.decision))
    }

    /**
     * Applies proxy liveness to a raw decision: a dead primary hands over to
     * the route's fallback proxy; with no usable fallback the kill switch
     * blocks, otherwise traffic goes direct. A live primary keeps its
     * fallback attached so the engine can retry it after a dial failure.
     */
    private fun resolve(decision: RouteDecision): RouteDecision {
        if (decision !is RouteDecision.Proxy) return decision
        val primary = proxies[decision.profileId]
        if (primary == null || !primary.enabled) {
            val fallback = decision.fallbackProfileId
                ?.let { proxies[it] }
                ?.takeIf { it.enabled && it.id != decision.profileId }
            if (fallback != null) return RouteDecision.Proxy(fallback.id)
            return if (settings.killSwitch) RouteDecision.Block else RouteDecision.Direct
        }
        val fallbackId = decision.fallbackProfileId
            ?.takeIf { it != decision.profileId }
            ?.let { proxies[it] }
            ?.takeIf { it.enabled }
            ?.id
        return RouteDecision.Proxy(decision.profileId, fallbackId)
    }

    companion object {
        fun empty(
            settings: AppSettings = AppSettings(),
            ownAddresses: Set<String> = emptySet()
        ): RoutingSnapshot = RoutingSnapshot(emptyList(), emptyMap(), emptyList(), settings, ownAddresses)
    }
}
