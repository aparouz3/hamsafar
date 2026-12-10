package hamsafar.domain

/**
 * Information available at routing time for a single flow.
 *
 * The TCP/IP layer above the TUN interface fills this in for every new
 * connection before any bytes are forwarded; the rule engine then decides
 * which proxy (if any) carries that flow.
 */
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
 * match wins.
 */
data class RoutingRule(
    val id: String,
    val enabled: Boolean = true,
    val apps: List<String> = emptyList(),
    val domains: List<String> = emptyList(),
    val ipCidrs: List<String> = emptyList(),
    val ports: List<Int> = emptyList(),
    val action: RouteDecision
)

/**
 * Ordered rule engine. Stateless; rebuilt whenever rules change.
 */
class RuleEngine(
    private val rules: List<RoutingRule>,
    private val defaultAction: RouteDecision,
    private val excludedUids: Set<Int> = emptySet()
) {
    fun route(flow: FlowInfo): RouteDecision {
        if (flow.uid in excludedUids) return RouteDecision.Direct

        for (rule in rules) {
            if (!rule.enabled) continue
            if (matches(rule, flow)) return rule.action
        }
        return defaultAction
    }

    private fun matches(rule: RoutingRule, flow: FlowInfo): Boolean {
        if (rule.apps.isNotEmpty() && (flow.packageName == null || flow.packageName !in rule.apps)) return false
        if (rule.domains.isNotEmpty()) {
            val domain = flow.domain ?: return false
            if (!rule.domains.any { domainMatches(domain, it) }) return false
        }
        if (rule.ipCidrs.isNotEmpty() && !rule.ipCidrs.any { ipMatches(flow.dstIp, it) }) return false
        if (rule.ports.isNotEmpty() && flow.dstPort !in rule.ports) return false
        return true
    }

    /**
     * Domain condition forms (as regex patterns, matching the full domain):
     *  - "example\\.com"   exact (escaped dot)
     *  - ".*\\.example\\.com"  any subdomain
     *  - "keyword"         keyword anywhere (raw string treated as regex)
     */
    private fun domainMatches(domain: String, condition: String): Boolean {
        val d = domain.trimEnd('.').lowercase()
        val pattern = condition.lowercase()
        try {
            return pattern.toRegex().matches(d)
        } catch (e: Exception) {
            return d == pattern
        }
    }

    /**
     * IPv4 CIDR match (e.g. "10.0.0.0/8", "192.168.0.0/16").
     * Only IPv4 implemented for M2; IPv6 handled in M3.
     */
    private fun ipMatches(ip: String, cidr: String): Boolean {
        val parts = cidr.split("/")
        if (parts.size != 2) return false
        val baseIp = parts[0]
        val prefixLen = parts[1].toIntOrNull() ?: return false
        val ipBytes = ipToBytes(ip)
        val baseBytes = ipToBytes(baseIp)
        if (ipBytes == null || baseBytes == null) return false

        // Compare only the first prefixLen bits
        val fullBytes = prefixLen / 8
        val remBits = prefixLen % 8
        for (i in 0 until fullBytes) {
            if (ipBytes[i] != baseBytes[i]) return false
        }
        if (remBits > 0 && fullBytes < 4) {
            val mask = (0xFF shl (8 - remBits)) and 0xFF
            val ipByte = ipBytes[fullBytes].toInt() and 0xFF
            val baseByte = baseBytes[fullBytes].toInt() and 0xFF
            if ((ipByte and mask) != (baseByte and mask)) return false
        }
        return true
    }

    private fun ipToBytes(ip: String): ByteArray? {
        val octets = ip.split(".")
        if (octets.size != 4) return null
        val arr = ByteArray(4)
        for (i in 0..3) {
            val v = octets[i].toIntOrNull()
            if (v == null || v !in 0..255) return null
            arr[i] = v.toByte()
        }
        return arr
    }
}