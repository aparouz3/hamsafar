package hamsafar.app.data.db

import hamsafar.app.data.referencedProxyIds
import hamsafar.domain.FlowInfo
import hamsafar.domain.ProxyProfile
import hamsafar.domain.ProxyType
import hamsafar.domain.RouteDecision
import hamsafar.domain.RoutingRule
import org.junit.Assert.assertEquals
import org.junit.Test

class MappersTest {

    @Test
    fun ruleRoundTripDirect() {
        val rule = RoutingRule(
            id = "r1",
            apps = listOf("com.a", "com.b"),
            domains = listOf("example.com", "*.example.com"),
            action = RouteDecision.Direct
        )
        val entity = rule.toEntity(position = 3)
        assertEquals(3, entity.position)
        assertEquals("DIRECT", entity.actionType)
        assertEquals(rule, entity.toDomain())
    }

    @Test
    fun ruleRoundTripProxyWithFilters() {
        val rule = RoutingRule(
            id = "r2",
            enabled = false,
            ipCidrs = listOf("10.0.0.0/8"),
            ports = listOf("443", "8000-8100"),
            protocols = setOf(FlowInfo.Protocol.UDP),
            action = RouteDecision.Proxy("p1")
        )
        val entity = rule.toEntity(0)
        assertEquals("PROXY", entity.actionType)
        assertEquals("p1", entity.actionProxyId)
        assertEquals(rule, entity.toDomain())
    }

    @Test
    fun ruleRoundTripBlock() {
        val rule = RoutingRule(id = "r3", action = RouteDecision.Block)
        assertEquals(rule, rule.toEntity(0).toDomain())
    }

    @Test
    fun multilineEncoding() {
        assertEquals("a\nb\nc", encodeList(listOf(" a ", "b", "", " c ")))
        assertEquals(listOf("a", "b", "c"), decodeList("a\nb\nc"))
        assertEquals(emptyList<String>(), decodeList(""))
        assertEquals(emptyList<String>(), decodeList("\n\n"))
    }

    @Test
    fun proxyRoundTrip() {
        val profile = ProxyProfile(
            id = "p1", name = "box", type = ProxyType.HTTP,
            host = "proxy.example", port = 3128, username = "u", password = "p", enabled = false
        )
        val entity = profile.toEntity()
        assertEquals("HTTP", entity.type)
        assertEquals(profile, entity.toDomain())
    }

    @Test
    fun referencedProxyIds() {
        val rules = listOf(
            RoutingRule("a", action = RouteDecision.Proxy("p1")),
            RoutingRule("b", action = RouteDecision.Direct),
            RoutingRule("c", action = RouteDecision.Proxy("p2")),
            RoutingRule("d", action = RouteDecision.Proxy("p1"))
        )
        assertEquals(setOf("p1", "p2"), rules.referencedProxyIds())
    }
}
