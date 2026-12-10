package hamsafar.domain

/**
 * Turns user input into compiled rule conditions and reports what is wrong.
 * Used by both the UI (to disable Save) and by the repository layer before
 * persisting a rule.
 */
object RuleValidator {

    enum class Field { ID, DOMAINS, IP_CIDRS, PORTS, ACTION, APPS }

    data class Issue(val ruleId: String, val field: Field, val value: String, val message: String)

    /**
     * Validates [rules]. When [knownProxyIds] is null the proxy-existence
     * check is skipped (useful while editing rules before profiles load).
     */
    fun validate(rules: List<RoutingRule>, knownProxyIds: Set<String>? = null): List<Issue> {
        val issues = ArrayList<Issue>()
        val seenIds = HashSet<String>()
        for (rule in rules) {
            if (!seenIds.add(rule.id)) {
                issues += Issue(rule.id, Field.ID, rule.id, "duplicate rule id")
            }
            for (domain in rule.domains) {
                if (!DomainMatcher.isValidPattern(domain)) {
                    issues += Issue(rule.id, Field.DOMAINS, domain, "unsupported domain pattern")
                }
            }
            for (cidr in rule.ipCidrs) {
                if (Cidr.parse(cidr) == null) {
                    issues += Issue(rule.id, Field.IP_CIDRS, cidr, "invalid IP or CIDR")
                }
            }
            if (rule.ports.isNotEmpty() && PortSet.parse(rule.ports) == null) {
                issues += Issue(rule.id, Field.PORTS, rule.ports.joinToString(","), "invalid port or range")
            }
            for (app in rule.apps) {
                if (app.isBlank() || app.contains(' ')) {
                    issues += Issue(rule.id, Field.APPS, app, "invalid package name")
                }
            }
            if (knownProxyIds != null) {
                val action = rule.action
                if (action is RouteDecision.Proxy && action.profileId !in knownProxyIds) {
                    issues += Issue(rule.id, Field.ACTION, action.profileId, "unknown proxy profile")
                }
            }
        }
        return issues
    }
}
