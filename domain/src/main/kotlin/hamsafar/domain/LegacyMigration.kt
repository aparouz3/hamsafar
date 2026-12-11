package hamsafar.domain

import kotlinx.serialization.Serializable

/**
 * The pre-v0.3 rule row. Rules lived in one global list with an action that
 * pointed at a proxy (or DIRECT/BLOCK); the new model moves each rule into the
 * include list of its route. Kept as a serializable DTO so old JSON exports
 * still import.
 */
@Serializable
data class LegacyRule(
    val id: String,
    val enabled: Boolean = true,
    val apps: List<String> = emptyList(),
    val domains: List<String> = emptyList(),
    val ipCidrs: List<String> = emptyList(),
    val ports: List<String> = emptyList(),
    val protocols: Set<FlowInfo.Protocol> = emptySet(),
    val actionType: String,
    val actionProxyId: String? = null,
    val position: Int = 0
)

data class MigrationResult(
    val routes: List<TunnelRoute>,
    val warnings: List<String> = emptyList()
)

/**
 * Pure translation from the old global rule list to per-route include lists.
 *
 * Order is preserved inside every list: old rows are fed in `position` order
 * and appended to their target route. A PROXY rule whose proxy no longer
 * exists becomes a DIRECT rule (never dropped) and produces a warning.
 */
object LegacyMigration {

    const val ACTION_DIRECT = "DIRECT"
    const val ACTION_BLOCK = "BLOCK"
    const val ACTION_PROXY = "PROXY"

    fun migrate(rules: List<LegacyRule>, proxyIdsInOrder: List<String>): MigrationResult {
        val warnings = ArrayList<String>()
        val includes = LinkedHashMap<String, MutableList<RouteEntry>>()
        for (id in proxyIdsInOrder) includes[id] = ArrayList()
        includes[RouteIds.DIRECT] = ArrayList()
        includes[RouteIds.BLOCK] = ArrayList()

        val ordered = rules.sortedWith(compareBy({ it.position }, { it.id }))
        for (rule in ordered) {
            val entry = RouteEntry(
                id = rule.id,
                enabled = rule.enabled,
                apps = rule.apps,
                domains = rule.domains,
                targets = rule.ipCidrs,
                ports = rule.ports,
                protocols = rule.protocols
            )
            val targetId = when (rule.actionType.uppercase()) {
                ACTION_PROXY -> {
                    val pid = rule.actionProxyId
                    if (pid != null && includes.containsKey(pid)) pid
                    else {
                        warnings += "rule ${rule.id}: proxy ${pid ?: "?"} is missing, moved to DIRECT"
                        RouteIds.DIRECT
                    }
                }
                ACTION_BLOCK -> RouteIds.BLOCK
                else -> RouteIds.DIRECT
            }
            includes.getValue(targetId).add(entry)
        }

        val routes = ArrayList<TunnelRoute>(proxyIdsInOrder.size + 2)
        for (id in proxyIdsInOrder) {
            routes += TunnelRoute(id, RouteKind.PROXY, includes.getValue(id).toList())
        }
        routes += TunnelRoute(RouteIds.DIRECT, RouteKind.DIRECT, includes.getValue(RouteIds.DIRECT).toList())
        routes += TunnelRoute(RouteIds.BLOCK, RouteKind.BLOCK, includes.getValue(RouteIds.BLOCK).toList())
        return MigrationResult(routes, warnings)
    }
}

/** Built-in routes that always exist, even with no rules. */
fun defaultRoutes(proxyIdsInOrder: List<String>): List<TunnelRoute> =
    proxyIdsInOrder.map { TunnelRoute(it, RouteKind.PROXY) } +
        TunnelRoute(RouteIds.DIRECT, RouteKind.DIRECT) +
        TunnelRoute(RouteIds.BLOCK, RouteKind.BLOCK)
