package hamsafar.domain.net

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HostResolverTest {

    /** Answers every query with [ip]; returns the server for shutdown. */
    private fun fakeDns(ip: String): Pair<DatagramSocket, Int> {
        val server = DatagramSocket(0, InetAddress.getLoopbackAddress())
        val port = server.localPort
        Thread {
            val buf = ByteArray(1500)
            while (!server.isClosed) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    server.receive(pkt)
                    val query = buf.copyOf(pkt.length)
                    val q = DnsCodec.parseQuery(query, 0, query.size) ?: continue
                    val resp = DnsCodec.buildResponse(query, query.size, q, ip, 60)
                    server.send(DatagramPacket(resp, resp.size, pkt.address, pkt.port))
                } catch (_: Exception) {
                    return@Thread
                }
            }
        }.apply { isDaemon = true }.start()
        return server to port
    }

    @Test
    fun resolvesThroughProtectedUdpAndCaches() {
        val (server, port) = fakeDns("203.0.113.7")
        val resolver = HostResolver(listOf("127.0.0.1:$port"), protect = { true })
        assertEquals(listOf("203.0.113.7"), resolver.resolveIps("example.com"))
        // Kill the server; a second lookup must come from the cache.
        server.close()
        assertEquals(listOf("203.0.113.7"), resolver.resolveIps("example.com"))
    }

    @Test
    fun literalAddressesBypassDns() {
        val resolver = HostResolver(emptyList(), protect = { true })
        assertEquals("1.2.3.4", resolver.resolveAddress("1.2.3.4")?.hostAddress)
    }

    @Test
    fun dynamicServersAreTriedBeforeStaticOnes() {
        val (dynamic, dynPort) = fakeDns("203.0.113.9")
        val (statik, staticPort) = fakeDns("203.0.113.10")
        try {
            val resolver = HostResolver(
                servers = listOf("127.0.0.1:$staticPort"),
                protect = { true },
                dynamicServers = { listOf(InetSocketAddress(InetAddress.getLoopbackAddress(), dynPort)) }
            )
            // The device network's resolver wins over the hardcoded fallback.
            assertEquals(listOf("203.0.113.9"), resolver.resolveIps("example.com"))
        } finally {
            dynamic.close()
            statik.close()
        }
    }

    @Test
    fun failedLookupsAreMemoizedBriefly() {
        // Nothing listening on expectably-dead ports: port 1 is reserved and
        // refuses instantly on loopback. A short timeout keeps the test fast.
        val resolver = HostResolver(
            servers = listOf("127.0.0.1:1"),
            protect = { true },
            timeoutMs = 100,
            systemResolve = { emptyList() },
            log = {}
        )
        val t0 = System.currentTimeMillis()
        val first = resolver.resolveIps("unresolvable.invalid")
        val elapsed = System.currentTimeMillis() - t0
        assertTrue("first (empty)", first.isEmpty())
        // Sanity: a dead single server still costs roughly one timeout.
        assertTrue("lookup bounded ($elapsed ms)", elapsed < 3_000)
        // Second lookup returns immediately from the negative cache.
        val t1 = System.currentTimeMillis()
        val second = resolver.resolveIps("unresolvable.invalid")
        val elapsed2 = System.currentTimeMillis() - t1
        assertTrue("second (empty)", second.isEmpty())
        assertTrue("second lookup memoized ($elapsed2 ms)", elapsed2 < 500)
    }

    @Test
    fun fakePoolAnswersAreRejected() {
        assertTrue(HostResolver.isFakeIp("198.18.0.1"))
        assertTrue(HostResolver.isFakeIp("198.19.255.254"))
        assertTrue(!HostResolver.isFakeIp("198.20.0.1"))
        assertTrue(!HostResolver.isFakeIp("93.184.216.34"))
        assertTrue(!HostResolver.isFakeIp("2001:db8::1"))
    }

    @Test
    fun parseIpsReadsARecordsFromResponse() {
        val query = DnsCodec.buildQuery(7, "example.com", DnsCodec.TYPE_A)
        val q = DnsCodec.parseQuery(query, 0, query.size)!!
        val resp = DnsCodec.buildResponse(query, query.size, q, "93.184.216.34", 60)
        assertEquals(listOf("93.184.216.34"), DnsCodec.parseIps(resp, resp.size))
    }

    @Test
    fun parseIpsReadsAaaaRecords() {
        val query = DnsCodec.buildQuery(9, "example.com", DnsCodec.TYPE_AAAA)
        val q = DnsCodec.parseQuery(query, 0, query.size)!!
        // Handcraft: same header shape as buildResponse but type AAAA, 16 rdata.
        val questionLen = q.endOffset - 12
        val out = ByteArray(12 + questionLen + 28)
        IpPacket.put16(out, 0, 9)
        IpPacket.put16(out, 2, 0x8180)
        IpPacket.put16(out, 4, 1)
        IpPacket.put16(out, 6, 1)
        IpPacket.put16(out, 8, 0)
        IpPacket.put16(out, 10, 0)
        System.arraycopy(query, 12, out, 12, questionLen)
        var o = 12 + questionLen
        out[o++] = 0xC0.toByte(); out[o++] = 0x0C
        IpPacket.put16(out, o, DnsCodec.TYPE_AAAA); o += 2
        IpPacket.put16(out, o, 1); o += 2
        IpPacket.put32(out, o, 60); o += 4
        IpPacket.put16(out, o, 16); o += 2
        val v6 = InetAddress.getByName("2001:db8::1").address
        System.arraycopy(v6, 0, out, o, 16)
        // Java renders IPv6 uncompressed; accept that exact form.
        assertEquals(listOf("2001:db8:0:0:0:0:0:1"), DnsCodec.parseIps(out, out.size))
    }
}
