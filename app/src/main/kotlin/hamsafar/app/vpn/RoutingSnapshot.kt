package hamsafar.app.vpn

import hamsafar.domain.AppSettings
import hamsafar.domain.FlowInfo
import hamsafar.domain.LanBypass
import hamsafar.domain.ProxyProfile
import hamsafar.domain.RouteDecision
import hamsafar.domain.RouteExplanation
import hamsafar.domain.RouteEntry
import hamsafar.domain.TunnelRoute
import hamsafar.domain.TunnelRouter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn

/**
 * Immutable snapshot of everything the data plane needs to route a flow.
 * Rebuilt whenever routes, proxies, exclusions or settings change; the
 * service keeps the latest one in an `@Volatile` field.
 */
class RoutingSnapshot(
    val routes: List<TunnelRoute>,
    val proxies: Map<String, ProxyProfile>,
    val globalExclusions: List<RouteEntry>,
    val settings: AppSettings
) {
    /** Parsed suspect sinkhole ranges from settings (default 10.10.34.0/24). */
    private val sinkhole = settings.suspectSinkholes()

    private val router = TunnelRouter(
        routes,
        globalExclusions + if (settings.lanBypass) LanBypass.entries() else emptyList(),
        settings.defaultAction(),
        isSinkhole = sinkhole::isSuspect,
        ownAddresses = setOf(HamsafarVpnService.TUN_ADDRESS, HamsafarVpnService.FAKE_DNS_ADDRESS),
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
        fun empty(settings: AppSettings = AppSettings()): RoutingSnapshot =
            RoutingSnapshot(emptyList(), emptyMap(), emptyList(), settings)
    }
}

/**
 * Bridges the Room/DataStore repositories to [RoutingSnapshot]. Subscribes
 * to all flows and emits a new snapshot on any change.
 */
class RoutingSnapshotSource(
    private val routes: hamsafar.app.data.RouteRepository,
    private val proxies: hamsafar.app.data.ProxyRepository,
    private val globals: hamsafar.app.data.GlobalExclusionRepository,
    private val settingsRepo: hamsafar.app.data.SettingsRepository
) {
    fun observe(): Flow<RoutingSnapshot> =
        combine(
            routes.observe(),
            proxies.observe(),
            globals.observe(),
            settingsRepo.settings
        ) { routeList, proxyList, globalList, settings ->
            RoutingSnapshot(
                routes = routeList,
                proxies = proxyList.associateBy { it.id },
                globalExclusions = globalList,
                settings = settings
            )
        }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)
}
