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
    private val router = TunnelRouter(
        routes,
        globalExclusions + if (settings.lanBypass) LanBypass.entries() else emptyList(),
        settings.defaultAction()
    )

    fun router(): TunnelRouter = router

    fun proxy(id: String): ProxyProfile? = proxies[id]?.takeIf { it.enabled }

    /** Routes one flow. [domain] is the fake-DNS name when dst is in the pool. */
    fun route(flow: FlowInfo): RouteDecision {
        val decision = router.route(flow)
        if (decision is RouteDecision.Proxy) {
            val profile = proxies[decision.profileId]
            if (profile == null || !profile.enabled) {
                return if (settings.killSwitch) RouteDecision.Block else RouteDecision.Direct
            }
        }
        return decision
    }

    /** Same routing decision plus the route/entry that produced it, for logs. */
    fun explain(flow: FlowInfo): RouteExplanation = router.explain(flow)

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
