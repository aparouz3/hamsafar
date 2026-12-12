package hamsafar.domain

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * v0.7.15: route isolation, auto-isolate, overlaps, exclusion cycles.
 *
 * Semantics under test (spec item 1):
 *  - live reference: A excludes B -> a flow matching B's includes never
 *    matches A; editing B's includes changes A's behaviour (nothing copied);
 *  - full-include interplay: a full-include route excluding B loses
 *    everything B includes;
 *  - cycles evaluate without infinite recursion and report a pair;
 *  - autoIsolate: every route implicitly excludes the includes of every
 *    higher-priority route (priority = list order);
 *  - overlaps(): same app/domain/target in >= 2 route includes, or in a
 *    route include also present in the global exclusions;
 *  - the log label `route:<name>:excluded-by-route:<other>`.
 */
class RouteIsolationTest {

    private fun flow(
        pkg: String? = "com.example.app",
        domain: String? = null,
        ip: String = "1.1.1.1",
        port: Int = 443
    ) = FlowInfo(
        protocol = FlowInfo.Protocol.TCP,
        srcIp = "10.10.0.2", dstIp = ip, srcPort = 40000, dstPort = port,
        uid = 10001, packageName = pkg, domain = domain
    )

    private fun entry(
        id: String,
        apps: List<String> = emptyList(),
        domains: List<String> = emptyList(),
        targets: List<String> = emptyList()
    ) = RouteEntry(id = id, apps = apps, domains = domains, targets = targets)

    private fun route(
        id: String,
        vararg includes: RouteEntry,
        excludes: Set<String> = emptySet(),
        fullInclude: Boolean = false,
        name: String = id
    ) = TunnelRoute(
        id = id, kind = RouteKind.PROXY, name = name,
        target = "p-$id", includes = includes.toList(),
        fullInclude = fullInclude, excludedRouteIds = excludes
    )

    // ---- live reference -------------------------------------------------

    @Test
    fun excludedRouteBlocksClaim() {
        val b = route("b", entry("b1", apps = listOf("com.example.app")))
        val a = route(
            "a", entry("a1", apps = listOf("com.example.app")),
            excludes = setOf("b")
        )
        val router = TunnelRouter(listOf(a, b))
        val e = router.explain(flow())
        assertEquals("b", e.routeId)
        assertEquals(RouteDecision.Proxy("p-b"), e.decision)
        assertEquals(
            listOf("route:a:excluded-by-route:b"),
            e.skippedLabels
        )
    }

    @Test
    fun liveReferenceTracksEditedIncludes() {
        // Editing B's include list must move A's behaviour with no copy made.
        val a = route(
            "a", entry("a1", apps = listOf("com.example.app")),
            excludes = setOf("b")
        )
        val bBefore = route("b", entry("b1", apps = listOf("other.app")))
        val before = TunnelRouter(listOf(a, bBefore))
        assertEquals("a", before.explain(flow()).routeId)

        val bAfter = route("b", entry("b1", apps = listOf("com.example.app")))
        val after = TunnelRouter(listOf(a, bAfter))
        assertEquals("b", after.explain(flow()).routeId)
    }

    @Test
    fun withoutIsolationFirstMatchWinsAsBefore() {
        // Backwards compatibility: no excludedRouteIds -> old semantics.
        val a = route("a", entry("a1", apps = listOf("com.example.app")))
        val b = route("b", entry("b1", apps = listOf("com.example.app")))
        assertEquals("a", TunnelRouter(listOf(a, b)).explain(flow()).routeId)
    }

    // ---- full-include interplay ----------------------------------------

    @Test
    fun fullIncludeLosesEverythingExcludedRouteIncludes() {
        // B owns gemini.google.com. Normally B claims it first, so the
        // carve-out only shows when B has a hole of its own: the flow then
        // must NOT leak into the full-include route (it used to).
        val b = route("b", entry("b1", domains = listOf("gemini.google.com")))
        val hole = b.copy(excludes = listOf(entry("bX", domains = listOf("gemini.google.com"))))
        val warpCarves = TunnelRoute(
            id = "warp", kind = RouteKind.PROXY, name = "Warp Iran",
            target = "p-warp", fullInclude = true,
            excludedRouteIds = setOf("b")
        )
        val warpPlain = warpCarves.copy(excludedRouteIds = emptySet())

        assertEquals("b", TunnelRouter(listOf(b, warpCarves)).explain(flow(domain = "gemini.google.com")).routeId)

        // Without isolation the hole leaks the flow into the full-include
        // route; with it, the item stays carved out and falls to default.
        assertEquals("warp", TunnelRouter(listOf(hole, warpPlain)).explain(flow(domain = "gemini.google.com")).routeId)
        val carved = TunnelRouter(listOf(hole, warpCarves)).explain(flow(domain = "gemini.google.com"))
        assertEquals(null, carved.routeId)
        assertEquals(RouteDecision.Direct, carved.decision)
        assertEquals(listOf("route:Warp Iran:excluded-by-route:b"), carved.skippedLabels)

        // Anything B does not include still reaches the full-include route.
        val rest = TunnelRouter(listOf(hole, warpCarves)).explain(flow(domain = "www.gstatic.com"))
        assertEquals("warp", rest.routeId)
    }

    // ---- cycles --------------------------------------------------------

    @Test
    fun cycleTerminatesAndReportsPair() {
        val a = route(
            "a", entry("a1", apps = listOf("com.example.app"), domains = listOf("shared.com")),
            excludes = setOf("b")
        )
        val b = route(
            "b", entry("b1", apps = listOf("com.example.app"), domains = listOf("shared.com")),
            excludes = setOf("a")
        )
        val router = TunnelRouter(listOf(a, b))
        // Both routes exclude each other: the shared flow matches neither and
        // falls to the default. Must terminate (no recursion).
        val e = router.explain(flow(domain = "shared.com"))
        assertEquals(null, e.routeId)
        assertEquals(RouteDecision.Direct, e.decision)
        assertEquals(2, e.skippedLabels.size)
        val cycles = router.exclusionCycles()
        assertEquals(1, cycles.size)
        assertEquals(setOf("a", "b"), setOf(cycles[0].routeA, cycles[0].routeB))
    }

    @Test
    fun exclusionOfSelfOrMissingRouteCarvesNothing() {
        val a = route(
            "a", entry("a1", apps = listOf("com.example.app")),
            excludes = setOf("a", "ghost")
        )
        val e = TunnelRouter(listOf(a)).explain(flow())
        assertEquals("a", e.routeId)
        assertTrue(e.skippedLabels.isEmpty())
        assertTrue(TunnelRouter(listOf(a)).exclusionCycles().isEmpty())
    }

    // ---- auto-isolate --------------------------------------------------

    @Test
    fun autoIsolateStopsHoleLeakingIntoLowerRoute() {
        // A (higher) declares domain d but carves it with its own exclude:
        // the flow matching d would normally leak into B (lower), which also
        // includes d. Auto-isolate makes d belong only to A: B refuses it and
        // the identity of the item is never silently re-homed.
        val a = TunnelRoute(
            id = "a", kind = RouteKind.PROXY, target = "p-a", name = "a",
            includes = listOf(entry("a1", domains = listOf("leak.com"))),
            excludes = listOf(entry("aX", domains = listOf("leak.com")))
        )
        val b = route("b", entry("b1", domains = listOf("leak.com")))

        assertEquals("b", TunnelRouter(listOf(a, b)).explain(flow(domain = "leak.com")).routeId)

        val on = TunnelRouter(listOf(a, b), autoIsolate = true)
        val e = on.explain(flow(domain = "leak.com"))
        assertEquals(null, e.routeId)
        assertEquals(RouteDecision.Direct, e.decision)
        assertEquals(listOf("route:b:excluded-by-route:a"), e.skippedLabels)
    }

    @Test
    fun autoIsolateLeavesDisjointRoutesAlone() {
        val a = route("a", entry("a1", apps = listOf("com.example.app")))
        val b = route("b", entry("b1", apps = listOf("other.app")))
        val router = TunnelRouter(listOf(a, b), autoIsolate = true)
        assertEquals("a", router.explain(flow()).routeId)
        assertEquals("b", router.explain(flow(pkg = "other.app")).routeId)
    }

    // ---- overlaps ------------------------------------------------------

    @Test
    fun overlapsReportsSharedItemsAndGlobalConflicts() {
        val a = route(
            "a",
            entry("a1", apps = listOf("com.google.android.googlequicksearchbox")),
            entry("a2", domains = listOf("GEMINI.google.com"), targets = listOf("1.2.3.4"))
        )
        val b = route(
            "b",
            entry("b1", domains = listOf("gemini.google.com"), targets = listOf("1.2.3.4"))
        )
        val globals = listOf(entry("g1", apps = listOf("com.google.android.googlequicksearchbox")))
        val found = TunnelRouter(listOf(a, b), globals).overlaps()
        val byKey = found.associateBy { it.kind to it.value }
        val app = byKey[OverlapKind.APP to "com.google.android.googlequicksearchbox"]
        assertEquals(listOf("a"), app?.routeIds)
        assertEquals(true, app?.globalExclusion)
        val dom = byKey[OverlapKind.DOMAIN to "gemini.google.com"]
        assertEquals(listOf("a", "b"), dom?.routeIds)
        assertEquals(false, dom?.globalExclusion)
        val tgt = byKey[OverlapKind.TARGET to "1.2.3.4"]
        assertEquals(listOf("a", "b"), tgt?.routeIds)
        // Exactly these three: no duplicates from the same route twice.
        assertEquals(3, found.size)
    }

    @Test
    fun noOverlapsWhenListsAreDisjoint() {
        val a = route("a", entry("a1", domains = listOf("only-a.com")))
        val b = route("b", entry("b1", domains = listOf("only-b.com")))
        assertTrue(TunnelRouter(listOf(a, b)).overlaps().isEmpty())
    }

    // ---- log label -----------------------------------------------------

    @Test
    fun skippedLabelUsesRouteNames() {
        val arman = TunnelRoute(
            id = "arman", kind = RouteKind.PROXY, name = "Arman", target = "p-arman",
            includes = listOf(entry("ar1", apps = listOf("com.google.android.googlequicksearchbox")))
        )
        val warp = TunnelRoute(
            id = "warp", kind = RouteKind.PROXY, name = "Warp Iran",
            target = "p-warp", fullInclude = true,
            excludedRouteIds = setOf("arman")
        )
        val g = flow(pkg = "com.google.android.googlequicksearchbox", domain = "www.gstatic.com")
        // Intact claim: Arman wins first, the full-include route is never
        // consulted and nothing is skipped.
        val e = TunnelRouter(listOf(arman, warp)).explain(g)
        assertEquals("arman", e.routeId)
        assertTrue(e.skippedLabels.isEmpty())

        // Broken claim (own hole): the full-include route must record the
        // skip with human names, not raw ids.
        val armanHole = arman.copy(
            excludes = listOf(entry("aX", apps = listOf("com.google.android.googlequicksearchbox")))
        )
        val e2 = TunnelRouter(listOf(armanHole, warp)).explain(g)
        assertEquals(null, e2.routeId)
        assertEquals(listOf("route:Warp Iran:excluded-by-route:Arman"), e2.skippedLabels)
    }
}
