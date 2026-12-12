package hamsafar.engine.win

import hamsafar.domain.Cidr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelSubnetTest {

    private fun cidrs(vararg s: String) = s.map { Cidr.parse(it)!! }

    @Test
    fun picksFirstFreeCandidate() {
        val pick = TunnelSubnet.pick(taken = cidrs("192.168.1.0/24", "10.0.0.0/8"))
        assertEquals("100.64.0.0/24", pick.network)
        assertEquals("100.64.0.1", pick.hostAddress)
        assertEquals("100.64.0.2", pick.dnsAddress)
        assertEquals(24, pick.prefix)
    }

    @Test
    fun skipsCollidingCandidates() {
        val taken = cidrs("100.64.0.0/24", "100.65.0.0/24", "172.16.0.0/12")
        val pick = TunnelSubnet.pick(taken)
        assertEquals("100.66.0.0/24", pick.network)
    }

    @Test
    fun avoidsTheAndroidOverlapBug() {
        // 172.16/12 is the classic Docker/Hyper-V range: a 172.19 tunnel would
        // silently swallow WSL/Docker traffic. Must never be produced.
        val taken = cidrs("172.16.0.0/12")
        val pick = TunnelSubnet.pick(taken)
        assertFalse(pick.network.startsWith("172."))
    }

    @Test
    fun overrideUsedWhenFree() {
        val pick = TunnelSubnet.pick(taken = cidrs("10.0.0.0/24"), override = "10.99.7.0/24")
        assertEquals("10.99.7.0/24", pick.network)
        assertEquals("10.99.7.1", pick.hostAddress)
        assertEquals("10.99.7.2", pick.dnsAddress)
    }

    @Test
    fun overrideIgnoredWhenColliding() {
        val pick = TunnelSubnet.pick(taken = cidrs("10.99.7.0/24"), override = "10.99.7.0/24")
        assertEquals("100.64.0.0/24", pick.network)
    }

    @Test
    fun conflictsDetectsOverlap() {
        val taken = cidrs("192.0.2.128/25")
        assertTrue(TunnelSubnet.conflicts("192.0.2.0/24", taken))
        assertFalse(TunnelSubnet.conflicts("198.19.255.0/24", taken))
    }

    @Test
    fun allCandidatesTakenFallsBackToLast() {
        val taken = TunnelSubnet.CANDIDATES.map { Cidr.parse(it)!! }
        val pick = TunnelSubnet.pick(taken)
        assertEquals(TunnelSubnet.CANDIDATES.last(), pick.network)
    }
}

class CidrOverlapTest {

    @Test
    fun overlapsIsSymmetric() {
        val a = Cidr.parse("192.0.2.0/24")!!
        val b = Cidr.parse("192.0.2.128/25")!!
        val c = Cidr.parse("198.18.0.0/15")!!
        assertTrue(a.overlaps(b))
        assertTrue(b.overlaps(a))
        assertFalse(a.overlaps(c))
        assertFalse(c.overlaps(a))
    }

    @Test
    fun baseIntAndNetworkAddress() {
        val c = Cidr.parse("100.66.3.7/24")!!
        assertEquals("100.66.3.0", c.networkAddress())
        assertEquals((100 shl 24) or (66 shl 16) or (3 shl 8), c.baseInt())
    }
}
