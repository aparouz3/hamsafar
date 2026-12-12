package hamsafar.app.vpn

import hamsafar.engine.RoutingSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn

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
                settings = settings,
                ownAddresses = setOf(HamsafarVpnService.TUN_ADDRESS, HamsafarVpnService.FAKE_DNS_ADDRESS)
            )
        }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)
}
