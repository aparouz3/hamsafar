package hamsafar.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeDnsTest {

    @Test
    fun deterministicSameIpForSameDomain() {
        val dns = FakeDns()
        val a = dns.resolve("www.example.com")
        val b = dns.resolve("www.example.com")
        assertNotNull(a)
        assertEquals(a, b)
        // fresh instance must allocate the same address
        assertEquals(a, FakeDns().resolve("www.example.com"))
    }

    @Test
    fun allocatesInsidePool() {
        val dns = FakeDns()
        val ip = dns.resolve("github.com")!!
        val base = FakeDns.ipv4ToLong("198.18.0.0")
        val value = FakeDns.ipv4ToLong(ip)
        assertTrue(value in base until (base + dns.poolSize()))
    }

    @Test
    fun differentDomainsDifferentIps() {
        val dns = FakeDns()
        val ips = listOf("a.example.com", "b.example.com", "c.example.com").map { dns.resolve(it)!! }
        assertEquals(3, ips.toSet().size)
        ips.forEach { assertNotEquals("", it) }
    }

    @Test
    fun reverseLookup() {
        val dns = FakeDns()
        val ip = dns.resolve("api.example.com")!!
        assertEquals("api.example.com", dns.reverseLookup(ip))
        assertNull(dns.reverseLookup("8.8.8.8"))
        assertNull(dns.reverseLookup("198.19.255.255"))
    }

    @Test
    fun reservedNamesNotFaked() {
        val dns = FakeDns()
        assertNull(dns.resolve("localhost"))
        assertNull(dns.resolve("printer.local"))
        assertNull(dns.resolve("router.lan"))
        assertNull(dns.resolve("foo.home.arpa"))
        assertNull(dns.resolve("single-label"))
        assertNull(dns.resolve("1.2.3.4"))
        assertNull(dns.resolve("bad label.example.com"))
        assertNull(dns.resolve(""))
    }

    @Test
    fun ttlExpiryReallocates() {
        val dns = FakeDns(ttlMs = 1_000)
        val ip = dns.resolve("example.com", nowMs = 0)!!
        assertEquals("example.com", dns.reverseLookup(ip, nowMs = 500))
        // expired: lookup misses and a new resolve succeeds
        assertNull(dns.reverseLookup(ip, nowMs = 1_000))
        val ip2 = dns.resolve("example.com", nowMs = 1_500)
        assertNotNull(ip2)
        assertEquals("example.com", dns.reverseLookup(ip2!!, nowMs = 1_500))
    }

    @Test
    fun evictExpiredSweepsOnlyOldEntries() {
        val dns = FakeDns(ttlMs = 1_000)
        dns.resolve("old.example.com", nowMs = 0)
        dns.resolve("new.example.com", nowMs = 1_400)
        dns.evictExpired(nowMs = 1_500)
        assertEquals(1, dns.size())
    }

    @Test
    fun capacityEvictsEldest() {
        val dns = FakeDns(capacity = 4)
        val firstIp = dns.resolve("host0.example.com", nowMs = 0)!!
        repeat(5) { i -> dns.resolve("host${i + 1}.example.com", nowMs = (i + 1).toLong()) }
        assertEquals(4, dns.size())
        assertNull(dns.reverseLookup(firstIp, nowMs = 10))
        val lastIp = dns.resolve("host5.example.com", nowMs = 10)!!
        assertEquals("host5.example.com", dns.reverseLookup(lastIp, nowMs = 10))
    }

    @Test
    fun clearEmptiesBothDirections() {
        val dns = FakeDns()
        val ip = dns.resolve("example.com")!!
        dns.clear()
        assertEquals(0, dns.size())
        assertNull(dns.reverseLookup(ip))
        assertNotNull(dns.resolve("example.com"))
    }

    @Test
    fun ipv4Helpers() {
        assertEquals(0xC0A80101L, FakeDns.ipv4ToLong("192.168.1.1"))
        assertEquals("192.168.1.1", FakeDns.longToIpv4(0xC0A80101L))
        assertEquals("198.18.0.0", FakeDns.longToIpv4(FakeDns.ipv4ToLong("198.18.0.0")))
    }

    @Test
    fun everyDomainGetsFakeIpInV0713Pool() {
        // v0.7.13 default: not just poisoned names — every routable domain
        // resolves into 198.18.0.0/15 so routing never depends on SNI.
        val dns = FakeDns()
        val names = listOf(
            "google.com", "www.google.com", "pornhub.com",
            "claude.ai", "chatgpt.com", "android.chat.openai.com",
            "youtube.com", "i.ytimg.com", "x.com", "instagram.com", "t.me"
        )
        val base = FakeDns.ipv4ToLong("198.18.0.0")
        val ips = names.map { n ->
            val ip = dns.resolve(n)!!
            val v = FakeDns.ipv4ToLong(ip)
            assertTrue("$n -> $ip outside pool", v >= base && v < base + 2 * 65536)
            assertEquals(n, dns.reverseLookup(ip))
            ip
        }
        assertEquals(names.size, ips.toSet().size)
    }
}
