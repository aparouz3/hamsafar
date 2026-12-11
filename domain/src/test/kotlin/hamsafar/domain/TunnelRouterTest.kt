package hamsafar.domain

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

class TunnelRouterTest {

    private fun flow(
        pkg: String? = "com.example.app",
        domain: String? = null,
        ip: String = "1.1.1.1",
        port: Int = 443,
        proto: FlowInfo.Protocol = FlowInfo.Protocol.TCP
    ) = FlowInfo(
        protocol = proto,
        srcIp = "10.10.0.2",
        dstIp = ip,
        srcPort = 40000,
        dstPort = port,
        uid = 10001,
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
    fun firstMatchingRouteWins() {
        val a = TunnelRoute("a", RouteKind.PROXY, includes = listOf(entry("a1", apps = listOf("com.example.app"))))
        val b = TunnelRoute("b", RouteKind.PROXY, includes = listOf(entry("b1", apps = listOf("com.example.app"))))
        val router = TunnelRouter(listOf(a, b))
        assertEquals(RouteDecision.Proxy("a"), router.route(flow()))
    }

    @Test
    fun fallbackTargetTravelsWithProxyDecision() {
        val route = TunnelRoute(
            "a", RouteKind.PROXY, target = "p1", fallbackTarget = "p2",
            includes = listOf(entry("a1", apps = listOf("com.example.app")))
        )
        val router = TunnelRouter(listOf(route))
        assertEquals(RouteDecision.Proxy("p1", "p2"), router.route(flow()))
    }

    @Test
    fun blankOrSelfFallbackIsDropped() {
        val blank = TunnelRoute(
            "a", RouteKind.PROXY, target = "p1",
            includes = listOf(entry("a1", apps = listOf("com.example.app")))
        )
        val self = TunnelRoute(
            "b", RouteKind.PROXY, target = "p1", fallbackTarget = "p1",
            includes = listOf(entry("b1", apps = listOf("com.example.app")))
        )
        assertEquals(RouteDecision.Proxy("p1"), TunnelRouter(listOf(blank)).route(flow()))
        assertEquals(RouteDecision.Proxy("p1"), TunnelRouter(listOf(self)).route(flow()))
    }

    @Test
    fun fullIncludeTakesLeftoversRegardlessOfPosition() {
        val specific = TunnelRoute(
            "a", RouteKind.PROXY,
            includes = listOf(entry("a1", apps = listOf("com.example.app")))
        )
        val full = TunnelRoute(
            RouteIds.DEFAULT, RouteKind.PROXY, target = "p9", fullInclude = true
        )
        // Full-include first in the list still loses to the specific route.
        val router = TunnelRouter(listOf(full, specific))
        assertEquals(RouteDecision.Proxy("a"), router.route(flow()))
        assertEquals(RouteDecision.Proxy("p9"), router.route(flow(pkg = "com.other.app")))
        val expl = router.explain(flow(pkg = "com.other.app"))
        assertEquals(RouteIds.DEFAULT, expl.routeId)
    }

    @Test
    fun fullIncludeRespectsOwnExcludes() {
        val full = TunnelRoute(
            RouteIds.DEFAULT, RouteKind.PROXY, target = "p9",
            excludes = listOf(entry("x1", domains = listOf("ads.example.com"))),
            fullInclude = true
        )
        val router = TunnelRouter(listOf(full), defaultAction = RouteDecision.Block)
        assertEquals(RouteDecision.Proxy("p9"), router.route(flow(domain = "www.example.com")))
        assertEquals(RouteDecision.Block, router.route(flow(domain = "ads.example.com")))
    }

    @Test
    fun fullIncludeNeverShadowsSpecificRoutes() {
        val full = TunnelRoute(RouteIds.DEFAULT, RouteKind.PROXY, target = "p9", fullInclude = true)
        val specific = TunnelRoute(
            "a", RouteKind.PROXY,
            includes = listOf(entry("a1", apps = listOf("com.example.app")))
        )
        // Even with full-include first, the specific route's entry is reachable.
        val router = TunnelRouter(listOf(full, specific))
        assertTrue(router.shadowedIncludeIds().isEmpty())
        assertEquals(RouteDecision.Proxy("a"), router.route(flow()))
    }

    @Test
    fun noMatchFallsToDefault() {
        val router = TunnelRouter(emptyList(), defaultAction = RouteDecision.Block)
        assertEquals(RouteDecision.Block, router.route(flow()))
    }

    @Test
    fun excludeSkipsRouteAndContinues() {
        val a = TunnelRoute(
            "a", RouteKind.PROXY,
            includes = listOf(entry("a1", apps = listOf("com.example.app"))),
            excludes = listOf(entry("aex", domains = listOf("ads.example.com")))
        )
        val b = TunnelRoute("b", RouteKind.PROXY, includes = listOf(entry("b1", apps = listOf("com.example.app"))))
        val router = TunnelRouter(listOf(a, b))

        assertEquals(RouteDecision.Proxy("a"), router.route(flow(domain = "api.example.com")))
        // domain learned from fake-DNS also drives exclude matching
        assertEquals(RouteDecision.Proxy("b"), router.route(flow(domain = "ads.example.com")))
    }

    @Test
    fun excludeBeatsIncludeInsideSameRoute() {
        val a = TunnelRoute(
            "a", RouteKind.PROXY,
            includes = listOf(entry("a1", apps = listOf("com.example.app"))),
            excludes = listOf(entry("aex", targets = listOf("1.1.1.1:443")))
        )
        val router = TunnelRouter(listOf(a), defaultAction = RouteDecision.Direct)
        assertEquals(RouteDecision.Direct, router.route(flow(ip = "1.1.1.1")))
        assertEquals(RouteDecision.Proxy("a"), router.route(flow(ip = "1.1.1.2")))
    }

    @Test
    fun ipPortExcludeUsesRealDestination() {
        val a = TunnelRoute(
            "a", RouteKind.PROXY,
            includes = listOf(entry("a1", apps = listOf("com.example.app"))),
            excludes = listOf(entry("aex", targets = listOf("1.1.1.1:443")))
        )
        val router = TunnelRouter(listOf(a))
        assertEquals(RouteDecision.Direct, router.route(flow(ip = "1.1.1.1", port = 443)))
        assertEquals(RouteDecision.Proxy("a"), router.route(flow(ip = "1.1.1.1", port = 80)))
    }

    @Test
    fun globalExclusionBeatsEverything() {
        val a = TunnelRoute("a", RouteKind.PROXY, includes = listOf(entry("a1", apps = listOf("com.example.app"))))
        val global = listOf(entry("g1", domains = listOf("example.com")))
        val router = TunnelRouter(listOf(a), global)
        val e = router.explain(flow(domain = "example.com"))
        assertEquals(RouteDecision.Direct, e.decision)
        assertTrue(e.globalExclusion)
    }

    @Test
    fun pseudoRoutesWork() {
        val direct = TunnelRoute(RouteIds.DIRECT, RouteKind.DIRECT, listOf(entry("d1", apps = listOf("com.game"))))
        val block = TunnelRoute(RouteIds.BLOCK, RouteKind.BLOCK, listOf(entry("b1", domains = listOf("ads.example.com"))))
        val router = TunnelRouter(listOf(direct, block))
        assertEquals(RouteDecision.Direct, router.route(flow(pkg = "com.game")))
        assertEquals(RouteDecision.Block, router.route(flow(pkg = "com.other", domain = "ads.example.com")))
    }

    @Test
    fun disabledEntriesAreIgnored() {
        val a = TunnelRoute(
            "a", RouteKind.PROXY,
            includes = listOf(entry("a1", apps = listOf("com.example.app")).copy(enabled = false))
        )
        val router = TunnelRouter(listOf(a), defaultAction = RouteDecision.Direct)
        assertEquals(RouteDecision.Direct, router.route(flow()))
    }

    @Test
    fun shadowDetection() {
        val wide = TunnelRoute("a", RouteKind.PROXY, listOf(entry("a1", apps = listOf("com.example.app", "com.other"))))
        val narrow = TunnelRoute("b", RouteKind.PROXY, listOf(entry("b1", apps = listOf("com.example.app"))))
        val router = TunnelRouter(listOf(wide, narrow))
        assertEquals(setOf("b1"), router.shadowedIncludeIds())
    }

    @Test
    fun catchAllShadowsEverythingBelow() {
        val a = TunnelRoute("a", RouteKind.PROXY, listOf(entry("a1")))
        val b = TunnelRoute("b", RouteKind.PROXY, listOf(entry("b1", domains = listOf("example.com"))))
        assertEquals(setOf("b1"), TunnelRouter(listOf(a, b)).shadowedIncludeIds())
    }

    @Test
    fun disallowedPackagesFromAppOnlyGlobals() {
        val global = listOf(
            entry("g1", apps = listOf("com.example.app")),
            RouteEntry(id = "g2", apps = listOf("com.mixed"), domains = listOf("example.com"))
        )
        val router = TunnelRouter(emptyList(), global)
        assertEquals(setOf("com.example.app"), router.disallowedPackages())
    }

    @Test
    fun overviewOrder() {
        val a = TunnelRoute(
            "a", RouteKind.PROXY,
            includes = listOf(entry("a1")),
            excludes = listOf(entry("a2"))
        )
        val rows = TunnelRouter(listOf(a), listOf(entry("g1"))).overview()
        assertEquals(
            listOf(
                OverviewScope.GLOBAL to "g1",
                OverviewScope.INCLUDE to "a1",
                OverviewScope.EXCLUDE to "a2",
                OverviewScope.DEFAULT to null
            ),
            rows.map { it.scope to it.entry?.id }
        )
    }

    @Test
    fun explainReportsRouteAndEntry() {
        val a = TunnelRoute("a", RouteKind.PROXY, listOf(entry("a1", apps = listOf("com.example.app"))))
        val e = TunnelRouter(listOf(a)).explain(flow())
        assertEquals("a", e.routeId)
        assertEquals("a1", e.matchedEntryId)
        assertEquals(RouteDecision.Proxy("a"), e.decision)
    }

    // ------------------------------------------------------------- needsSni

    @Test
    fun needsSniTrueForUnknownDomainOnMatchingConditions() {
        val route = TunnelRoute(
            "ai", RouteKind.PROXY, target = "p1",
            includes = listOf(entry("ai1", apps = listOf("com.example.app"), domains = listOf("claude.ai")))
        )
        val router = TunnelRouter(listOf(route))
        // Real-IP flow, domain unknown: SNI could flip the route.
        assertTrue(router.needsSni(flow(domain = null)))
        // App does not match: no point reading the ClientHello.
        assertEquals(false, router.needsSni(flow(pkg = "com.other.app", domain = null)))
    }

    @Test
    fun needsSniFalseWithoutDomainRules() {
        val route = TunnelRoute("a", RouteKind.PROXY, listOf(entry("a1")))
        val router = TunnelRouter(listOf(route))
        assertEquals(false, router.needsSni(flow(domain = null)))
    }

    @Test
    fun needsSniRespectsPortConditions() {
        val route = TunnelRoute(
            "ai", RouteKind.PROXY, target = "p1",
            includes = listOf(RouteEntry(id = "ai1", domains = listOf("claude.ai"), ports = listOf("443")))
        )
        val router = TunnelRouter(listOf(route))
        assertTrue(router.needsSni(flow(port = 443, domain = null)))
        assertEquals(false, router.needsSni(flow(port = 80, domain = null)))
    }

    @Test
    fun needsSniIgnoresIpTargetsForSinkholeFlows() {
        val route = TunnelRoute(
            "ai", RouteKind.PROXY, target = "p1",
            includes = listOf(RouteEntry(id = "ai1", domains = listOf("claude.ai"), targets = listOf("1.1.1.1")))
        )
        val router = TunnelRouter(listOf(route), isSinkhole = { it == "10.10.34.36" })
        assertTrue(router.needsSni(flow(ip = "1.1.1.1", domain = null)))
        assertEquals(false, router.needsSni(flow(ip = "10.10.34.36", domain = null)))
    }
}