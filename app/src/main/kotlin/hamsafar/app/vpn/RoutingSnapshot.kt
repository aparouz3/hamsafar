package hamsafar.app.vpn

import hamsafar.domain.AppSettings
import hamsafar.domain.FlowInfo
import hamsafar.domain.ProxyProfile
import hamsafar.domain.RouteDecision
import hamsafar.domain.RoutingRule
import hamsafar.domain.RuleEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn

/**
 * Immutable snapshot of everything the data plane needs to route a flow.
 * Rebuilt whenever rules, proxies or settings change in the repositories;
 * the service keeps the latest one in an `@Volatile` field.
 */
class RoutingSnapshot(
    val rules: List<RoutingRule>,
    val proxies: Map<String, ProxyProfile>,
    val settings: AppSettings
) {
    fun engine(): RuleEngine = RuleEngine(rules, settings.defaultAction())

    fun proxy(id: String): ProxyProfile? = proxies[id]?.takeIf { it.enabled }

    /** Routes one flow. [domain] is the fake-DNS name when dst is in the pool. */
    fun route(flow: FlowInfo): RouteDecision {
        val decision = engine().route(flow)
        if (decision is RouteDecision.Proxy) {
            val profile = proxies[decision.profileId]
            if (profile == null || !profile.enabled) {
                return if (settings.killSwitch) RouteDecision.Block else RouteDecision.Direct
            }
        }
        return decision
    }

    companion object {
        fun empty(settings: AppSettings = AppSettings()): RoutingSnapshot =
            RoutingSnapshot(emptyList(), emptyMap(), settings)
    }
}

/**
 * Bridges the Room/DataStore repositories to [RoutingSnapshot]. Subscribes
 * to all three flows and emits a new snapshot on any change.
 */
class RoutingSnapshotSource(
    private val rules: hamsafar.app.data.RuleRepository,
    private val proxies: hamsafar.app.data.ProxyRepository,
    private val settingsRepo: hamsafar.app.data.SettingsRepository
) {
    fun observe(): Flow<RoutingSnapshot> =
        combine(rules.observe(), proxies.observe(), settingsRepo.settings) { ruleList, proxyList, settings ->
            RoutingSnapshot(
                rules = ruleList,
                proxies = proxyList.associateBy { it.id },
                settings = settings
            )
        }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)
}
