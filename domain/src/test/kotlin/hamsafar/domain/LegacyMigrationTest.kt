package hamsafar.domain

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

class LegacyMigrationTest {

    private fun rule(
        id: String,
        action: String,
        proxy: String? = null,
        position: Int = 0,
        apps: List<String> = emptyList(),
        domains: List<String> = emptyList()
    ) = LegacyRule(
        id = id,
        apps = apps,
        domains = domains,
        actionType = action,
        actionProxyId = proxy,
        position = position
    )

    @Test
    fun proxyRulesMoveIntoTheirRoutePreservingOrder() {
        val rules = listOf(
            rule("r1", "PROXY", "p1", 0, apps = listOf("com.b")),
            rule("r2", "PROXY", "p1", 1, apps = listOf("com.a")),
            rule("r3", "PROXY", "p2", 2),
            rule("r4", "DIRECT", position = 3),
            rule("r5", "BLOCK", position = 4)
        )
        val result = LegacyMigration.migrate(rules, listOf("p1", "p2"))
        assertEquals(listOf("p1", "p2", RouteIds.DIRECT, RouteIds.BLOCK), result.routes.map { it.id })
        val p1 = result.routes.first { it.id == "p1" }
        assertEquals(listOf("r1", "r2"), p1.includes.map { it.id })
        assertEquals(listOf("com.b"), p1.includes[0].apps)
        assertEquals(listOf("r4"), result.routes.first { it.id == RouteIds.DIRECT }.includes.map { it.id })
        assertEquals(listOf("r5"), result.routes.first { it.id == RouteIds.BLOCK }.includes.map { it.id })
        assertTrue(result.warnings.isEmpty())
    }

    @Test
    fun unknownProxyFallsBackToDirectWithWarning() {
        val result = LegacyMigration.migrate(
            listOf(rule("r1", "PROXY", "gone", apps = listOf("com.a"))),
            listOf("p1")
        )
        val direct = result.routes.first { it.id == RouteIds.DIRECT }
        assertEquals(listOf("r1"), direct.includes.map { it.id })
        assertEquals(1, result.warnings.size)
    }

    @Test
    fun missingProxyFallsBackToDirect() {
        val result = LegacyMigration.migrate(listOf(rule("r1", "PROXY")), emptyList())
        assertEquals(listOf("r1"), result.routes.first { it.id == RouteIds.DIRECT }.includes.map { it.id })
    }

    @Test
    fun ipCidrsBecomeTargets() {
        val r = LegacyRule(
            id = "r1",
            ipCidrs = listOf("10.0.0.0/8"),
            ports = listOf("443"),
            protocols = setOf(FlowInfo.Protocol.TCP),
            actionType = "DIRECT"
        )
        val entry = LegacyMigration.migrate(listOf(r), emptyList())
            .routes.first { it.id == RouteIds.DIRECT }.includes.single()
        assertEquals(listOf("10.0.0.0/8"), entry.targets)
        assertEquals(listOf("443"), entry.ports)
        assertEquals(setOf(FlowInfo.Protocol.TCP), entry.protocols)
    }

    @Test
    fun emptyInputStillProducesBuiltInRoutes() {
        val result = LegacyMigration.migrate(emptyList(), listOf("p1"))
        assertEquals(listOf("p1", RouteIds.DIRECT, RouteIds.BLOCK), result.routes.map { it.id })
        assertTrue(result.routes.all { it.includes.isEmpty() })
    }
}