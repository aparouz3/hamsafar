package hamsafar.app.ui

import hamsafar.domain.FlowInfo
import hamsafar.domain.ProxyProfile
import hamsafar.domain.ProxyType
import hamsafar.domain.RouteKind
import hamsafar.domain.RuleEntry
import hamsafar.domain.TunnelRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UiFormatTest {

    private val proxies = listOf(
        ProxyProfile(id = "p1", name = "Fast", type = ProxyType.SOCKS5, host = "h", port = 1080)
    )

    @Test
    fun proxyNameResolvesKnownProxy() {
        assertEquals("Fast", UiFormat.proxyName(TunnelRoute("p1", RouteKind.PROXY), proxies))
    }

    @Test
    fun proxyNameNullWhenMissing() {
        assertNull(UiFormat.proxyName(TunnelRoute("gone", RouteKind.PROXY), proxies))
    }

    @Test
    fun catchAllEntryIsStar() {
        assertEquals("*", UiFormat.entrySummary(RuleEntry("e")) { "$it" })
    }

    @Test
    fun summaryJoinsAllPartsInOrder() {
        val entry = RuleEntry(
            id = "e",
            apps = listOf("a", "b"),
            domains = listOf("example.com"),
            targets = listOf("1.2.3.4"),
            ports = listOf("443"),
            protocols = setOf(FlowInfo.Protocol.TCP, FlowInfo.Protocol.UDP)
        )
        assertEquals(
            "example.com · 1.2.3.4 · :443 · TCP+UDP · 2 apps",
            UiFormat.entrySummary(entry) { "$it apps" }
        )
    }

    @Test
    fun summaryUsesInjectedAppsLabel() {
        assertEquals("1 اپ", UiFormat.entrySummary(RuleEntry("e", apps = listOf("a"))) { "$it اپ" })
    }
}
