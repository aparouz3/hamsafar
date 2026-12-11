package hamsafar.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.7.5 precedence: a destination inside a suspect DNS sinkhole must never
 * be matched by IP-based global exclusions (LAN bypass), and app/domain rules
 * must still decide it.
 */
class SinkholeRoutingTest {

    private val sinkhole = Sinkhole()
    private val isSinkhole: (String) -> Boolean = sinkhole::isSuspect

    private fun flow(
        pkg: String? = "com.google.android.youtube",
        domain: String? = null,
        ip: String = "10.10.34.36",
        port: Int = 443
    ) = FlowInfo(
        protocol = FlowInfo.Protocol.TCP,
        srcIp = "172.19.0.1",
        dstIp = ip,
        srcPort = 40000,
        dstPort = port,
        uid = 10293,
        packageName = pkg,
        domain = domain
    )

    private fun entry(
        id: String,
        apps: List<String> = emptyList(),
        domains: List<String> = emptyList(),
        targets: List<String> = emptyList()
    ) = RouteEntry(id = id, apps = apps, domains = domains, targets = targets)

    @Test
    fun sinkholeWithKnownDomainIsNotDirectViaLanBypass() {
        val route = TunnelRoute(
            "proxy",
            RouteKind.PROXY,
            target = "p1",
            includes = listOf(entry("r1", domains = listOf("x.com")))
        )
        val router = TunnelRouter(
            listOf(route),
            globalExclusions = LanBypass.entries(),
            isSinkhole = isSinkhole
        )
        val e = router.explain(flow(domain = "x.com"))
        assertEquals(RouteDecision.Proxy("p1"), e.decision)
        assertFalse(e.globalExclusion)
        assertTrue(e.poisonedDestination)
    }

    @Test
    fun sinkholeWithAppRuleStillProxied() {
        val route = TunnelRoute(
            "proxy",
            RouteKind.PROXY,
            target = "p1",
            includes = listOf(entry("r1", apps = listOf("com.google.android.youtube")))
        )
        val router = TunnelRouter(
            listOf(route),
            globalExclusions = LanBypass.entries(),
            isSinkhole = isSinkhole
        )
        assertEquals(RouteDecision.Proxy("p1"), router.route(flow()))
    }

    @Test
    fun sinkholeWithoutDomainIgnoresIpRulesAndFallsToDefault() {
        val route = TunnelRoute(
            "ip-route",
            RouteKind.PROXY,
            target = "p1",
            includes = listOf(entry("r1", targets = listOf("10.10.34.36")))
        )
        val router = TunnelRouter(
            listOf(route),
            globalExclusions = LanBypass.entries(),
            defaultAction = RouteDecision.Block,
            isSinkhole = isSinkhole
        )
        val e = router.explain(flow(domain = null))
        // The IP-based include must not match; the LAN bypass must not match.
        assertEquals(RouteDecision.Block, e.decision)
        assertFalse(e.globalExclusion)
        assertTrue(e.poisonedDestination)
    }

    @Test
    fun realLanAddressStillBypassed() {
        val router = TunnelRouter(
            emptyList(),
            globalExclusions = LanBypass.entries(),
            isSinkhole = isSinkhole
        )
        val e = router.explain(flow(ip = "10.0.5.7", pkg = "com.android.chrome"))
        assertEquals(RouteDecision.Direct, e.decision)
        assertTrue(e.globalExclusion)
        assertFalse(e.poisonedDestination)
    }

    @Test
    fun fakePoolAddressIsNotSinkholeAndRoutesNormally() {
        val route = TunnelRoute(
            "proxy",
            RouteKind.PROXY,
            target = "p1",
            includes = listOf(entry("r1", domains = listOf("*.googlevideo.com")))
        )
        val router = TunnelRouter(listOf(route), isSinkhole = isSinkhole)
        val e = router.explain(flow(ip = "198.18.3.4", domain = "rr1.googlevideo.com"))
        assertEquals(RouteDecision.Proxy("p1"), e.decision)
        assertFalse(e.poisonedDestination)
    }

    @Test
    fun appGlobalExclusionStillAppliesToSinkhole() {
        // An app-only global exclusion is not IP-based, so it keeps working.
        val global = listOf(entry("g-app", apps = listOf("com.example.bank")))
        val router = TunnelRouter(emptyList(), global, isSinkhole = isSinkhole)
        val e = router.explain(flow(pkg = "com.example.bank", domain = "x.com"))
        assertEquals(RouteDecision.Direct, e.decision)
        assertTrue(e.globalExclusion)
    }
}
