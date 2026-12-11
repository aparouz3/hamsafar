package hamsafar.app.data.db

import hamsafar.domain.FlowInfo
import hamsafar.domain.ProxyProfile
import hamsafar.domain.ProxyType
import hamsafar.domain.RouteKind
import hamsafar.domain.RouteEntry
import hamsafar.domain.TunnelRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MappersTest {

    @Test
    fun listEncodingTrimsAndDropsBlanks() {
        assertEquals("a\nb", encodeList(listOf(" a ", "", "b")))
        assertEquals(listOf("a", "b"), decodeList(" a \n\n b\n"))
        assertEquals(emptyList<String>(), decodeList("   "))
    }

    @Test
    fun protocolsRoundTripAndIgnoreGarbage() {
        val set = setOf(FlowInfo.Protocol.TCP, FlowInfo.Protocol.UDP)
        assertEquals(set, decodeProtocols(encodeProtocols(set)))
        assertEquals(setOf(FlowInfo.Protocol.TCP), decodeProtocols("tcp,bogus"))
        assertEquals(emptySet<FlowInfo.Protocol>(), decodeProtocols(""))
    }

    @Test
    fun routeRoundTripsThroughEntities() {
        val route = TunnelRoute(
            id = "p1",
            kind = RouteKind.PROXY,
            includes = listOf(
                RouteEntry(
                    id = "i1",
                    apps = listOf("com.a"),
                    domains = listOf("example.com"),
                    targets = listOf("1.2.3.4:443"),
                    ports = listOf("80"),
                    protocols = setOf(FlowInfo.Protocol.TCP)
                )
            ),
            excludes = listOf(RouteEntry(id = "e1", domains = listOf("ads.example")), RouteEntry(id = "e2")),
            enabled = false,
            fullInclude = true
        )
        val parts = route.toEntities(position = 3)
        val routeRow = parts.first() as RouteEntity
        val entries = parts.drop(1).filterIsInstance<RouteEntryEntity>()

        assertEquals(3, routeRow.position)
        assertFalse(routeRow.enabled)
        assertEquals(2, entries.count { it.listType == LIST_EXCLUDE })

        val back = routeRow.toDomain(entries)
        assertEquals(route, back)
        assertEquals(listOf("e1", "e2"), back.excludes.map { it.id })
        assertEquals("1.2.3.4:443", back.includes.first().targets.first())
        assertTrue(back.fullInclude)
    }

    @Test
    fun entriesKeepPerListOrder() {
        val parts = TunnelRoute(
            "p",
            RouteKind.DIRECT,
            includes = listOf(RouteEntry("a"), RouteEntry("b"), RouteEntry("c"))
        ).toEntities(0)
        val back = (parts.first() as RouteEntity).toDomain(parts.drop(1).filterIsInstance<RouteEntryEntity>())
        assertEquals(listOf("a", "b", "c"), back.includes.map { it.id })
    }

    @Test
    fun globalExclusionRoundTrip() {
        val entry = RouteEntry(id = "g1", domains = listOf("lan"), apps = listOf("com.b"))
        val entity = entry.toGlobalEntity(2)
        assertEquals(2, entity.position)
        assertEquals(entry, entity.toDomain())
    }

    @Test
    fun unknownProtocolTokensAreDroppedNotFatal() {
        assertTrue(decodeProtocols("UDP,x").contains(FlowInfo.Protocol.UDP))
    }

    @Test
    fun proxyRoundTrip() {
        val profile = ProxyProfile(
            id = "x",
            name = "n",
            type = ProxyType.HTTP,
            host = "h",
            port = 8080,
            username = "u",
            password = "p",
            enabled = false
        )
        val entity = profile.toEntity()
        assertEquals("HTTP", entity.type)
        assertEquals(profile, entity.toDomain())
    }
}
