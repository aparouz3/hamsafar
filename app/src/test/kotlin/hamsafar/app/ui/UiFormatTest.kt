package hamsafar.app.ui

import hamsafar.domain.FlowInfo
import hamsafar.domain.ProxyProfile
import hamsafar.domain.ProxyType
import hamsafar.domain.RouteKind
import hamsafar.domain.RouteEntry
import hamsafar.domain.TunnelRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UiFormatTest {

    private val proxies = listOf(
        ProxyProfile(id = "p1", name = "Fast", type = ProxyType.SOCKS5, host = "h", port = 1080)
    )

    @Test
    fun routeTitleUsesTargetProxyName() {
        assertEquals("Fast", UiFormat.routeTitle(TunnelRoute("r1", RouteKind.PROXY, target = "p1"), proxies))
    }

    @Test
    fun routeTitlePrefersRouteName() {
        val route = TunnelRoute("r1", RouteKind.PROXY, name = "My route", target = "p1")
        assertEquals("My route", UiFormat.routeTitle(route, proxies))
    }

    @Test
    fun routeTitleNullWhenProxyMissing() {
        assertNull(UiFormat.routeTitle(TunnelRoute("r1", RouteKind.PROXY, target = "gone"), proxies))
    }

    @Test
    fun catchAllEntryIsStar() {
        assertEquals("*", UiFormat.entrySummary(RouteEntry("e"), { s: String -> s }))
    }

    @Test
    fun summaryJoinsAllPartsInOrder() {
        val entry = RouteEntry(
            id = "e",
            apps = listOf("a", "b"),
            domains = listOf("example.com"),
            targets = listOf("1.2.3.4"),
            ports = listOf("443"),
            protocols = setOf(FlowInfo.Protocol.TCP, FlowInfo.Protocol.UDP)
        )
        val names = mapOf("a" to "Alpha", "b" to "Beta")
        assertEquals(
            "example.com · 1.2.3.4 · :443 · TCP+UDP · Alpha, Beta",
            UiFormat.entrySummary(entry, { names[it] ?: it })
        )
    }

    @Test
    fun summaryResolvesAppDisplayNames() {
        assertEquals(
            "1 اپ",
            UiFormat.entrySummary(RouteEntry("e", apps = listOf("a")), { "1 اپ" })
        )
        assertEquals(
            "Telegram, WhatsApp +2",
            UiFormat.entrySummary(
                RouteEntry("e", apps = listOf("p1", "p2", "p3", "p4")),
                { pkg -> mapOf("p1" to "Telegram", "p2" to "WhatsApp", "p3" to "X", "p4" to "Y").getValue(pkg) },
                maxApps = 2,
                moreLabel = { head, n -> "$head +$n" }
            )
        )
    }

    @Test
    fun summaryFallsBackToPackageName() {
        assertEquals("com.gone.app", UiFormat.entrySummary(RouteEntry("e", apps = listOf("com.gone.app")), { s: String -> s }))
    }
}
