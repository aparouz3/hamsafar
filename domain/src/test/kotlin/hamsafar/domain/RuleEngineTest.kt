package hamsafar.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class RuleEngineTest {
    private val proxyA = RouteDecision.Proxy("proxy-a")
    private val proxyB = RouteDecision.Proxy("proxy-b")
    private val direct: RouteDecision = RouteDecision.Direct
    private val block: RouteDecision = RouteDecision.Block

    private fun flow(
        protocol: FlowInfo.Protocol = FlowInfo.Protocol.TCP,
        srcIp: String = "10.0.0.2",
        dstIp: String = "1.2.3.4",
        srcPort: Int = 12345,
        dstPort: Int = 443,
        uid: Int = 10123,
        pkg: String? = "com.example.app",
        domain: String? = "example.com"
    ) = FlowInfo(protocol, srcIp, dstIp, srcPort, dstPort, uid, pkg, domain)

    @Test
    fun firstMatchWins() {
        val engine = RuleEngine(
            rules = listOf(
                RoutingRule("1", action = proxyA, apps = listOf("com.example.app")),
                RoutingRule("2", action = proxyB, apps = listOf("com.example.app"))
            ),
            defaultAction = direct
        )
        assertEquals(proxyA, engine.route(flow()))
    }

    @Test
    fun disabledRuleSkipped() {
        val engine = RuleEngine(
            rules = listOf(
                RoutingRule("1", enabled = false, action = proxyA, apps = listOf("com.example.app")),
                RoutingRule("2", action = proxyB, apps = listOf("com.example.app"))
            ),
            defaultAction = direct
        )
        assertEquals(proxyB, engine.route(flow()))
    }

    @Test
    fun defaultActionWhenNoMatch() {
        val engine = RuleEngine(
            rules = listOf(RoutingRule("1", action = proxyA, apps = listOf("other.app"))),
            defaultAction = block
        )
        assertEquals(block, engine.route(flow()))
    }

    @Test
    fun appPackageMatch() {
        val engine = RuleEngine(
            rules = listOf(RoutingRule("1", action = proxyA, apps = listOf("com.chrome", "com.firefox"))),
            defaultAction = direct
        )
        assertEquals(proxyA, engine.route(flow(pkg = "com.chrome")))
        assertEquals(proxyA, engine.route(flow(pkg = "com.firefox")))
        assertEquals(direct, engine.route(flow(pkg = "com.other")))
    }

    @Test
    fun domainMatch() {
        val engine = RuleEngine(
            rules = listOf(RoutingRule("1", action = proxyA, domains = listOf("example\\.com", "test\\.org"))),
            defaultAction = direct
        )
        assertEquals(proxyA, engine.route(flow(domain = "example.com")))
        assertEquals(proxyA, engine.route(flow(domain = "test.org")))
        assertEquals(direct, engine.route(flow(domain = "other.net")))
    }

    @Test
    fun andCombination() {
        val engine = RuleEngine(
            rules = listOf(RoutingRule("1", action = proxyA, apps = listOf("com.chrome"), domains = listOf("example\\.com"))),
            defaultAction = direct
        )
        assertEquals(proxyA, engine.route(flow(pkg = "com.chrome", domain = "example.com")))
        assertEquals(direct, engine.route(flow(pkg = "com.chrome", domain = "other.com")))
        assertEquals(direct, engine.route(flow(pkg = "com.other", domain = "example.com")))
    }

    @Test
    fun excludedUidBypassesRules() {
        val engine = RuleEngine(
            rules = listOf(RoutingRule("1", action = proxyA, apps = listOf("com.example.app"))),
            defaultAction = direct,
            excludedUids = setOf(10999)
        )
        assertEquals(direct, engine.route(flow(uid = 10999, pkg = "com.example.app")))
    }

    @Test
    fun portMatch() {
        val engine = RuleEngine(
            rules = listOf(RoutingRule("1", action = proxyA, ports = listOf(443, 80))),
            defaultAction = direct
        )
        assertEquals(proxyA, engine.route(flow(dstPort = 443)))
        assertEquals(proxyA, engine.route(flow(dstPort = 80)))
        assertEquals(direct, engine.route(flow(dstPort = 22)))
    }

    @Test
    fun ipCidrPrefixMatch() {
        val engine = RuleEngine(
            rules = listOf(RoutingRule("1", action = proxyA, ipCidrs = listOf("10.0.0.0/8", "192.168.0.0/16"))),
            defaultAction = direct
        )
        assertEquals(proxyA, engine.route(flow(dstIp = "10.1.2.3")))
        assertEquals(proxyA, engine.route(flow(dstIp = "192.168.5.6")))
        assertEquals(direct, engine.route(flow(dstIp = "172.16.0.1")))
    }
}