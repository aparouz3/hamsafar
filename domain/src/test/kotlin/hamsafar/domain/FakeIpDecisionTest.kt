package hamsafar.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.7.14 decisions: the DNS-time fake-IP rule (E2/E3), the SNI-wait skip
 * rule (E2) and the tunnel's own addresses bypassing LAN-bypass (E4).
 */
class FakeIpDecisionTest {

    private fun flow(
        pkg: String? = "com.openai.chatgpt",
        domain: String? = null,
        dstIp: String = "93.184.216.34",
        dstPort: Int = 443
    ) = FlowInfo(
        protocol = FlowInfo.Protocol.TCP,
        srcIp = "192.0.2.1", dstIp = dstIp,
        srcPort = 40000, dstPort = dstPort,
        uid = 1000, packageName = pkg, domain = domain
    )

    private fun proxyRoute(id: String, name: String, vararg entries: RouteEntry) = TunnelRoute(
        id = id, kind = RouteKind.PROXY, name = name, target = "p1",
        includes = entries.toList()
    )

    private fun router(
        vararg routes: TunnelRoute,
        globals: List<RouteEntry> = emptyList(),
        default: RouteDecision = RouteDecision.Direct
    ) = TunnelRouter(
        routes = routes.toList(),
        globalExclusions = globals,
        defaultAction = default
    )

    // ---- DNS-time fake-IP decision (E2/E3) ----

    @Test
    fun appOnlyProxyForcesFakeIpBecauseDnsHasNoUid() {
        val r = router(
            proxyRoute("r1", "Static IP", RouteEntry(id = "e-app", apps = listOf("com.openai.chatgpt"))),
            default = RouteDecision.Direct
        )
        // Claude's DNS answer cannot know which app asks, so a real answer
        // would lose the domain and the app-only route with it.
        assertTrue(r.needsFakeIp("claude.ai", "160.79.104.10"))
        assertTrue(r.needsFakeIp("chatgpt.com", "104.18.32.47"))
    }

    @Test
    fun fullIncludeProxyForcesFakeIp() {
        val r = TunnelRouter(
            routes = listOf(TunnelRoute(id = "r1", kind = RouteKind.PROXY, name = "All", target = "p1", fullInclude = true)),
            defaultAction = RouteDecision.Direct
        )
        assertTrue(r.needsFakeIp("example.org", "93.184.216.34"))
    }

    @Test
    fun globalDomainExclusionKeepsRealAnswer() {
        val r = router(
            proxyRoute("r1", "Static IP", RouteEntry(id = "e-app", apps = listOf("com.openai.chatgpt"))),
            globals = listOf(RouteEntry(id = "g-bank", domains = listOf(".mybank.ir"))),
            default = RouteDecision.Direct
        )
        assertFalse(r.needsFakeIp("mybank.ir", "185.55.225.25"))
        assertFalse(r.needsFakeIp("login.mybank.ir", "185.55.225.25"))
        // The exclusion does not leak to other names.
        assertTrue(r.needsFakeIp("example.org", "93.184.216.34"))
    }

    @Test
    fun domainScopedProxyEntryOnlyClaimsMatchingNames() {
        val r = router(
            proxyRoute("r1", "YouTube", RouteEntry(id = "e-yt", domains = listOf(".youtube.com"))),
            default = RouteDecision.Direct
        )
        assertTrue(r.needsFakeIp("www.youtube.com", "142.250.185.78"))
        assertFalse(r.needsFakeIp("example.org", "93.184.216.34"))
    }

    @Test
    fun noProxyAnywhereKeepsRealAnswers() {
        val r = router(default = RouteDecision.Direct)
        assertFalse(r.needsFakeIp("example.org", "93.184.216.34"))
    }

    @Test
    fun proxyDefaultActionForcesFakeIpWithoutAnyRoute() {
        val r = router(default = RouteDecision.Proxy("p1"))
        assertTrue(r.needsFakeIp("example.org", "93.184.216.34"))
    }

    @Test
    fun directNamedRouteAloneKeepsRealAnswer() {
        // An explicit DIRECT domain rule that no proxy can override.
        val r = TunnelRouter(
            routes = listOf(
                TunnelRoute(
                    id = "r1", kind = RouteKind.DIRECT, name = "Direct bank", target = RouteIds.DIRECT,
                    includes = listOf(RouteEntry(id = "e-bank", domains = listOf(".mybank.ir")))
                )
            ),
            defaultAction = RouteDecision.Direct
        )
        assertFalse(r.needsFakeIp("mybank.ir", "185.55.225.25"))
        assertFalse(r.needsFakeIp("anything.example", "93.184.216.34"))
    }

    // ---- SNI-wait skip (E2) ----

    @Test
    fun appOnlyMatchNeedsNoSniWait() {
        val r = router(
            proxyRoute("r1", "Static IP", RouteEntry(id = "e-app", apps = listOf("com.openai.chatgpt"))),
            default = RouteDecision.Direct
        )
        val f = flow(pkg = "com.openai.chatgpt", domain = null, dstIp = "104.18.32.47")
        assertEquals("route:Static IP:entry:e-app", r.matchedLabel(r.explain(f)))
        assertFalse("app-only decision is final; waiting for SNI only adds latency", r.needsSni(f))
    }

    @Test
    fun domainScopedRouteStillNeedsSniWhenDomainUnknown() {
        val r = router(
            proxyRoute("r1", "YouTube", RouteEntry(id = "e-yt", domains = listOf(".youtube.com"))),
            default = RouteDecision.Proxy("p1")
        )
        val unknown = flow(domain = null, dstIp = "142.250.185.78")
        assertTrue(r.needsSni(unknown))
        assertFalse("a known domain never waits", r.needsSni(flow(domain = "youtube.com", dstIp = "142.250.185.78")))
    }

    // ---- Tunnel's own addresses (E4) ----

    @Test
    fun tunnelOwnAddressesNeverMatchLanBypass() {
        val r = TunnelRouter(
            routes = LanBypass.entries().map { e ->
                TunnelRoute(
                    id = "lan", kind = RouteKind.DIRECT, name = "LAN", target = RouteIds.DIRECT,
                    includes = listOf(e)
                )
            },
            ownAddresses = setOf("192.0.2.1", "192.0.2.2"),
            defaultAction = RouteDecision.Proxy("p1")
        )
        val dns = r.explain(flow(pkg = null, dstIp = "192.0.2.2", dstPort = 853))
        assertEquals(RouteDecision.Direct, dns.decision)
        assertEquals("tunnel-own-address", dns.matchedEntryId)
        val tun = r.explain(flow(pkg = null, dstIp = "192.0.2.1"))
        assertEquals("tunnel-own-address", tun.matchedEntryId)
        // A real LAN address is still bypassed by the LAN rule, not by us.
        val lan = r.explain(flow(pkg = null, dstIp = "172.16.5.5"))
        assertTrue(lan.matchedEntryId!!.startsWith("lan"))
    }

    @Test
    fun tunnelAddressesAreOutsideEveryBypassRange() {
        // 192.0.2.0/24 is TEST-NET-1 (RFC 5737) and must not overlap LAN
        // bypass or the fake-IP pool 198.18.0.0/15.
        val bypass = LanBypass.entries().filter { it.targets.isNotEmpty() }
        for (own in listOf("192.0.2.1", "192.0.2.2")) {
            for (e in bypass) {
                val hit = e.targets.any { range ->
                    val parts = range.split('/')
                    if (parts.size != 2 || !parts[0].contains('.')) return@any false
                    val prefix = parts[1].toInt()
                    val mask = if (prefix == 0) 0 else (-1 shl (32 - prefix))
                    val net = parts[0].split('.').fold(0) { acc, p -> (acc shl 8) or p.toInt() }
                    val ip = own.split('.').fold(0) { acc, p -> (acc shl 8) or p.toInt() }
                    (ip and mask) == (net and mask)
                }
                assertFalse("$own must not fall inside LAN bypass entry ${e.id}", hit)
            }
        }
    }
}
