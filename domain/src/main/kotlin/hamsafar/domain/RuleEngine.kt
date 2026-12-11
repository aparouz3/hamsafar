package hamsafar.domain

/**
 * Information available at routing time for a single flow.
 *
 * The TCP/IP layer above the TUN interface fills this in for every new
 * connection before any bytes are forwarded; the rule engine then decides
 * which proxy (if any) carries that flow.
 *
 * [domain] is set when [dstIp] came from the fake-DNS pool, i.e. the app
 * resolved the name locally and the real DNS query never left the device.
 */
@kotlinx.serialization.Serializable
data class FlowInfo(
    val protocol: Protocol,
    val srcIp: String,
    val dstIp: String,
    val srcPort: Int,
    val dstPort: Int,
    val uid: Int,
    val packageName: String?,
    val domain: String? = null
) {
    enum class Protocol { TCP, UDP }
}

/**
 * A single routing rule. All non-empty condition lists are AND-combined
 * inside one rule; several rules are evaluated in order and the first
 * match wins. A rule with no conditions matches every flow (catch-all).
 *
 * Condition forms:
 *  - apps      exact package names
 *  - domains   "example.com" | "*.example.com" | ".example.com" (see DomainMatcher)
 *  - ipCidrs   IPv4/IPv6 literals or CIDRs, bare address treated as /32 or /128
 *  - ports     "443" and "8000-8100" entries (see PortSet)
 *  - protocols restrict to TCP and/or UDP; empty = both
 */
data class RoutingRule(
    val id: String,
    val enabled: Boolean = true,
    val apps: List<String> = emptyList(),
    val domains: List<String> = emptyList(),
    val ipCidrs: List<String> = emptyList(),
    val ports: List<String> = emptyList(),
    val protocols: Set<FlowInfo.Protocol> = emptySet(),
    val action: RouteDecision
)

/**
 * Ordered rule engine. Conditions are compiled once in the constructor;
 * [route] is a pure lookup safe to call per flow from the data plane.
 */
class RuleEngine(
    rules: List<RoutingRule>,
    private val defaultAction: RouteDecision,
    private val excludedUids: Set<Int> = emptySet()
) {
    private class Compiled(
        val rule: RoutingRule,
        val cidrs: List<Cidr>,
        val ports: PortSet?
    )

    private val compiled: List<Compiled> = rules
        .filter { it.enabled }
        .map { rule ->
            Compiled(
                rule = rule,
                cidrs = rule.ipCidrs.mapNotNull { Cidr.parse(it) },
                ports = if (rule.ports.isEmpty()) null else PortSet.parse(rule.ports)
            )
        }

    fun route(flow: FlowInfo): RouteDecision {
        if (flow.uid in excludedUids) return RouteDecision.Direct

        for (c in compiled) {
            if (matches(c, flow)) return c.rule.action
        }
        return defaultAction
    }

    private fun matches(c: Compiled, flow: FlowInfo): Boolean {
        val rule = c.rule

        if (rule.protocols.isNotEmpty() && flow.protocol !in rule.protocols) return false

        if (rule.apps.isNotEmpty() && (flow.packageName == null || flow.packageName !in rule.apps)) return false

        if (rule.domains.isNotEmpty()) {
            val domain = flow.domain ?: return false
            if (rule.domains.none { DomainMatcher.matches(domain, it) }) return false
        }

        if (rule.ipCidrs.isNotEmpty()) {
            if (c.cidrs.isEmpty()) return false
            if (c.cidrs.none { it.contains(flow.dstIp) }) return false
        }

        if (c.ports != null && !c.ports.contains(flow.dstPort)) return false

        return true
    }
}
