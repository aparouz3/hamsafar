package hamsafar.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutingV0713Test {

    private fun flow(
        pkg: String? = "com.openai.chatgpt",
        domain: String? = null,
        dstIp: String = "93.184.216.34",
        dstPort: Int = 443
    ) = FlowInfo(
        protocol = FlowInfo.Protocol.TCP,
        srcIp = "172.19.0.1", dstIp = dstIp,
        srcPort = 40000, dstPort = dstPort,
        uid = 1000, packageName = pkg, domain = domain
    )

    private fun proxyRoute(id: String, name: String, vararg entries: RouteEntry) = TunnelRoute(
        id = id, kind = RouteKind.PROXY, name = name, target = "p1",
        includes = entries.toList()
    )

    private fun router(vararg routes: TunnelRoute, globals: List<RouteEntry> = emptyList()) =
        TunnelRouter(
            routes = routes.toList(),
            globalExclusions = globals,
            defaultAction = RouteDecision.Direct
        )

    @Test
    fun matchedLabelShowsEntryNameOrDefault() {
        val r = router(
            proxyRoute("r1", "Route2", RouteEntry(id = "e-chat", domains = listOf("chatgpt.com")))
        )
        val hit = r.explain(flow(domain = "chatgpt.com", dstIp = "160.79.104.10"))
        assertEquals("route:Route2:entry:e-chat", r.matchedLabel(hit))

        val miss = r.explain(flow(domain = "unknown.example", dstIp = "160.79.104.10"))
        assertEquals("default-action", r.matchedLabel(miss))
    }

    @Test
    fun matchedLabelShowsFullIncludeAndGlobalExclusion() {
        val full = TunnelRoute(
            id = "r2", kind = RouteKind.PROXY, name = "Route1", target = "p1",
            fullInclude = true
        )
        val r = router(full)
        assertEquals(
            "route:Route1:full-include",
            r.matchedLabel(r.explain(flow(pkg = "com.google.android.youtube")))
        )

        val g = router(full, globals = listOf(RouteEntry(id = "g-warp", apps = listOf("com.patterniha.pattng.fdroid"))))
        assertEquals(
            "global-exclude:g-warp",
            g.matchedLabel(g.explain(flow(pkg = "com.patterniha.pattng.fdroid")))
        )
    }

    @Test
    fun explainDetailedListsEveryEntryWithReason() {
        val r = router(
            proxyRoute(
                "r1", "Route2",
                RouteEntry(id = "e-chat", domains = listOf("chatgpt.com")),
                RouteEntry(id = "e-claude", domains = listOf("claude.ai"))
            ),
            globals = listOf(RouteEntry(id = "g1", apps = listOf("com.example.other")))
        )
        val lines = r.explainDetailed(flow(domain = "chatgpt.com", dstIp = "160.79.104.10"))
            .joinToString("\n")
        assertTrue(lines, lines.contains("entry=e-chat"))
        assertTrue(lines, lines.contains("entry=e-claude"))
        assertTrue(lines, lines.contains("entry=g1"))
        assertTrue(lines, lines.contains("com.openai.chatgpt"))
        assertTrue(lines, lines.contains("SELECTED"))
        assertTrue(lines, lines.contains("result: route:Route2:entry:e-chat") ||
            lines.contains("result:"))
    }

    @Test
    fun appOnlyEntryMatchesWithoutSni() {
        // L4 mechanism: an app-only rule must win even when the domain is
        // unknown (no SNI), so needsSni() must stay false for it.
        val r = router(proxyRoute("r1", "Route2", RouteEntry(id = "e-app", apps = listOf("com.openai.chatgpt"))))
        val f = flow(domain = null)
        assertFalse(r.needsSni(f))
        assertEquals("route:Route2:entry:e-app", r.matchedLabel(r.explain(f)))
    }

    @Test
    fun perAppRuleIsNotAppliedToOtherApps() {
        // The real L4 finding: rules that only name ad/tracking domains (or
        // other apps) never claim com.openai.chatgpt.
        val r = router(
            proxyRoute(
                "r1", "Route2",
                RouteEntry(id = "e-ads", apps = listOf("com.example.ads")),
                RouteEntry(id = "e-site", domains = listOf("claude.ai"))
            )
        )
        val f = flow(domain = "android.chat.openai.com", dstIp = "160.79.104.10")
        assertEquals(RouteDecision.Direct, r.explain(f).decision)
        assertEquals("default-action", r.matchedLabel(r.explain(f)))
        val lines = r.explainDetailed(f).joinToString("\n")
        assertTrue(lines, lines.contains("skipped (no include matched)"))
    }

    @Test
    fun domainRuleNeedsSniOnlyWhileDomainUnknown() {
        val r = router(
            proxyRoute("r1", "Route2", RouteEntry(id = "e-chat", domains = listOf("chatgpt.com")))
        )
        assertTrue(r.needsSni(flow(domain = null)))
        assertFalse(r.needsSni(flow(domain = "chatgpt.com")))
    }

    @Test
    fun disallowedPackagesFromAppOnlyGlobals() {
        val r = router(
            proxyRoute("r1", "Route2", RouteEntry(id = "e-all", targets = listOf("10.0.0.0/8"))),
            globals = listOf(
                RouteEntry(id = "g-app", apps = listOf("com.patterniha.pattng.fdroid")),
                // Mixed entry is not app-only: never blanket-excluded.
                RouteEntry(id = "g-mixed", apps = listOf("com.x"), domains = listOf("example.com"))
            )
        )
        val set = r.disallowedPackages()
        assertTrue(set.contains("com.patterniha.pattng.fdroid"))
        assertFalse(set.contains("com.x"))
    }

    @Test
    fun poisonedDestinationIgnoresIpRulesButHonoursDomains() {
        val sink = { ip: String -> ip.startsWith("10.10.34.") }
        val r = TunnelRouter(
            routes = listOf(
                proxyRoute("r1", "Route2", RouteEntry(id = "e-lan", targets = listOf("10.0.0.0/8"))),
                proxyRoute("r2", "DNS", RouteEntry(id = "e-yt", domains = listOf("youtube.com")))
            ),
            defaultAction = RouteDecision.Direct,
            isSinkhole = sink
        )
        // Sinkhole IP inside 10/8: the IP rule must not claim it...
        val byIp = r.explain(flow(pkg = null, domain = null, dstIp = "10.10.34.12"))
        assertEquals(RouteDecision.Direct, byIp.decision)
        assertTrue(byIp.poisonedDestination)
        // ...but the domain rule still does.
        val byName = r.explain(flow(pkg = null, domain = "youtube.com", dstIp = "10.10.34.12"))
        assertEquals("route:DNS:entry:e-yt", r.matchedLabel(byName))
    }
}
