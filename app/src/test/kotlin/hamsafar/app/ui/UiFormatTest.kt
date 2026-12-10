package hamsafar.app.ui

import hamsafar.domain.FlowInfo
import hamsafar.domain.ProxyProfile
import hamsafar.domain.ProxyType
import hamsafar.domain.RouteDecision
import hamsafar.domain.RoutingRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UiFormatTest {

    private fun proxy(id: String, name: String) = ProxyProfile(
        id = id, name = name, type = ProxyType.SOCKS5, host = "127.0.0.1", port = 1080
    )

    @Test
    fun proxyActionLabelResolvesName() {
        val proxies = listOf(proxy("p1", "Work VPN"))
        assertEquals(
            "Work VPN",
            UiFormat.proxyActionLabel(RouteDecision.Proxy("p1"), proxies)
        )
    }

    @Test
    fun proxyActionLabelFallsBackToId() {
        assertEquals(
            "missing",
            UiFormat.proxyActionLabel(RouteDecision.Proxy("missing"), emptyList())
        )
    }

    @Test
    fun proxyActionLabelNullForDirectAndBlock() {
        assertNull(UiFormat.proxyActionLabel(RouteDecision.Direct, emptyList()))
        assertNull(UiFormat.proxyActionLabel(RouteDecision.Block, emptyList()))
    }

    @Test
    fun ruleSummaryEmptyWhenNoConditions() {
        val rule = RoutingRule(id = "r", action = RouteDecision.Direct)
        assertEquals("", UiFormat.ruleSummary(rule) { n -> "$n apps" })
    }

    @Test
    fun ruleSummaryJoinsAllConditionPartsInOrder() {
        val rule = RoutingRule(
            id = "r",
            enabled = true,
            apps = listOf("com.example.a", "com.example.b"),
            domains = listOf("example.com", "*.ads.example"),
            ipCidrs = listOf("203.0.113.0/24"),
            ports = listOf("443", "8000-8100"),
            protocols = setOf(FlowInfo.Protocol.TCP),
            action = RouteDecision.Block
        )
        assertEquals(
            "example.com, *.ads.example · 203.0.113.0/24 · :443,8000-8100 · TCP · 2 apps",
            UiFormat.ruleSummary(rule) { n -> "$n apps" }
        )
    }

    @Test
    fun ruleSummaryUsesInjectedAppsLabel() {
        val rule = RoutingRule(
            id = "r",
            apps = listOf("com.example.a"),
            action = RouteDecision.Direct
        )
        assertEquals("۱ اپ", UiFormat.ruleSummary(rule) { n -> "$n اپ" })
    }

    @Test
    fun ruleSummaryProtocolsBoth() {
        val rule = RoutingRule(
            id = "r",
            protocols = linkedSetOf(FlowInfo.Protocol.TCP, FlowInfo.Protocol.UDP),
            action = RouteDecision.Direct
        )
        assertEquals("TCP+UDP", UiFormat.ruleSummary(rule) { n -> "$n" })
    }
}
