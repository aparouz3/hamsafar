package hamsafar.domain

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleValidatorTest {

    @Test
    fun validRulesProduceNoIssues() {
        val rules = listOf(
            RoutingRule("1", apps = listOf("com.example.app"), domains = listOf("example.com", "*.example.com"), ports = listOf("443", "8000-8100"), action = RouteDecision.Proxy("p1")),
            RoutingRule("2", ipCidrs = listOf("10.0.0.0/8", "2001:db8::/32", "1.2.3.4"), action = RouteDecision.Direct)
        )
        assertEquals(emptyList<RuleValidator.Issue>(), RuleValidator.validate(rules, setOf("p1")))
    }

    @Test
    fun duplicateIdsReported() {
        val rules = listOf(
            RoutingRule("x", action = RouteDecision.Direct),
            RoutingRule("x", action = RouteDecision.Block)
        )
        val issues = RuleValidator.validate(rules)
        assertEquals(1, issues.size)
        assertEquals(RuleValidator.Field.ID, issues[0].field)
    }

    @Test
    fun badDomainPatternReported() {
        val rules = listOf(RoutingRule("1", domains = listOf("foo*bar.com"), action = RouteDecision.Direct))
        val issues = RuleValidator.validate(rules)
        assertEquals(1, issues.size)
        assertEquals(RuleValidator.Field.DOMAINS, issues[0].field)
    }

    @Test
    fun badCidrReported() {
        val rules = listOf(RoutingRule("1", ipCidrs = listOf("10.0.0.0/99"), action = RouteDecision.Direct))
        val issues = RuleValidator.validate(rules)
        assertEquals(1, issues.size)
        assertEquals(RuleValidator.Field.IP_CIDRS, issues[0].field)
    }

    @Test
    fun badPortReported() {
        val rules = listOf(RoutingRule("1", ports = listOf("70000"), action = RouteDecision.Direct))
        val issues = RuleValidator.validate(rules)
        assertEquals(1, issues.size)
        assertEquals(RuleValidator.Field.PORTS, issues[0].field)
    }

    @Test
    fun unknownProxyReportedOnlyWhenIdsProvided() {
        val rules = listOf(RoutingRule("1", action = RouteDecision.Proxy("missing")))
        assertEquals(0, RuleValidator.validate(rules).size)
        val issues = RuleValidator.validate(rules, setOf("other"))
        assertEquals(1, issues.size)
        assertEquals(RuleValidator.Field.ACTION, issues[0].field)
    }

    @Test
    fun badPackageReported() {
        val rules = listOf(RoutingRule("1", apps = listOf("com.example app"), action = RouteDecision.Direct))
        val issues = RuleValidator.validate(rules)
        assertEquals(1, issues.size)
        assertEquals(RuleValidator.Field.APPS, issues[0].field)
    }
}

class ProxyProfileSerializationTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun roundTrip() {
        val profile = ProxyProfile(
            id = "p1", name = "Frankfurt", type = ProxyType.SOCKS5,
            host = "proxy.example.net", port = 1080, username = "u", password = "p"
        )
        val text = json.encodeToString(ProxyProfile.serializer(), profile)
        assertTrue(text.contains("\"SOCKS5\""))
        assertEquals(profile, json.decodeFromString(ProxyProfile.serializer(), text))
    }

    @Test
    fun optionalFieldsDefault() {
        val profile = json.decodeFromString(
            ProxyProfile.serializer(),
            """{"id":"p2","name":"HTTP box","type":"HTTP","host":"h.example","port":3128}"""
        )
        assertEquals(null, profile.username)
        assertEquals(true, profile.enabled)
    }
}
