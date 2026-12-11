package hamsafar.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ExportImportTest {

    private val proxy = ProxyProfile(
        id = "p1",
        name = "office",
        type = ProxyType.SOCKS5,
        host = "10.0.0.5",
        port = 1080
    )

    @Test
    fun v2RoundTrip() {
        val routes = listOf(
            TunnelRoute(
                "p1", RouteKind.PROXY,
                includes = listOf(RouteEntry(id = "e1", apps = listOf("com.example.app"))),
                excludes = listOf(RouteEntry(id = "e2", domains = listOf("ads.example.com")))
            ),
            TunnelRoute(RouteIds.DIRECT, RouteKind.DIRECT),
            TunnelRoute(RouteIds.BLOCK, RouteKind.BLOCK),
            TunnelRoute(RouteIds.DEFAULT, RouteKind.DIRECT, fullInclude = true)
        )
        val global = listOf(RouteEntry(id = "g1", targets = listOf("192.168.0.0/16")))
        val text = ExportCodec.export(listOf(proxy), routes, global)
        val imported = ExportCodec.import(text)
        assertEquals(2, imported.fromVersion)
        assertEquals(listOf(proxy), imported.proxies)
        assertEquals(routes, imported.routes)
        assertEquals(global, imported.globalExclusions)
    }

    @Test
    fun v1ImportMigratesRules() {
        val legacy = ExportV1(
            proxies = listOf(proxy),
            rules = listOf(
                LegacyRule(id = "r1", apps = listOf("com.a"), actionType = "PROXY", actionProxyId = "p1", position = 0),
                LegacyRule(id = "r2", domains = listOf("blocked.example"), actionType = "BLOCK", position = 1)
            )
        )
        val text = kotlinx.serialization.json.Json.encodeToString(ExportV1.serializer(), legacy)
        val imported = ExportCodec.import(text)
        assertEquals(1, imported.fromVersion)
        assertEquals(listOf("p1", RouteIds.DIRECT, RouteIds.BLOCK), imported.routes.map { it.id })
        assertEquals(listOf("r1"), imported.routes[0].includes.map { it.id })
        assertEquals(listOf("r2"), imported.routes[2].includes.map { it.id })
    }

    @Test
    fun unknownFieldsAreIgnored() {
        val text = """{"version":2,"proxies":[],"routes":[],"globalExclusions":[],"futureField":42}"""
        val imported = ExportCodec.import(text)
        assertEquals(2, imported.fromVersion)
        assertTrue(imported.routes.isNotEmpty())
    }

    @Test
    fun corruptInputThrowsFriendlyError() {
        try {
            ExportCodec.import("not json")
            fail("expected ExportException")
        } catch (e: ExportException) {
            assertTrue(e.message.orEmpty().contains("JSON"))
        }
        try {
            ExportCodec.import("""{"version":99}""")
            fail("expected ExportException")
        } catch (_: ExportException) {
            // expected
        }
    }
}
