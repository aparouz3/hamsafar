package hamsafar.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CidrTest {

    @Test
    fun ipv4Prefixes() {
        val c = Cidr.parse("192.168.0.0/16")!!
        assertEquals(16, c.prefixBits)
        assertTrue(c.contains("192.168.1.1"))
        assertTrue(c.contains("192.168.255.255"))
        assertFalse(c.contains("192.169.0.1"))
        assertFalse(c.contains("127.0.0.1"))
    }

    @Test
    fun bareAddressBecomesHostPrefix() {
        val c = Cidr.parse("203.0.113.7")!!
        assertEquals(32, c.prefixBits)
        assertTrue(c.contains("203.0.113.7"))
        assertFalse(c.contains("203.0.113.8"))
    }

    @Test
    fun slashZeroMatchesAllV4() {
        val c = Cidr.parse("0.0.0.0/0")!!
        assertTrue(c.contains("8.8.8.8"))
        assertTrue(c.contains("255.255.255.255"))
        assertFalse(c.contains("::1"))
    }

    @Test
    fun hostBitsAreMasked() {
        val c = Cidr.parse("10.1.2.3/8")!!
        assertEquals("10.0.0.0/8", c.toString())
        assertTrue(c.contains("10.200.1.1"))
    }

    @Test
    fun ipv6Prefixes() {
        val c = Cidr.parse("2001:db8::/32")!!
        assertTrue(c.contains("2001:db8:abcd::1"))
        assertTrue(c.contains("2001:db8::"))
        assertFalse(c.contains("2001:db9::1"))
        assertFalse(c.contains("10.0.0.1"))
    }

    @Test
    fun ipv6BareAddress() {
        val c = Cidr.parse("::1")!!
        assertEquals(128, c.prefixBits)
        assertTrue(c.contains("::1"))
        assertTrue(c.contains("0:0:0:0:0:0:0:1"))
        assertFalse(c.contains("::2"))
    }

    @Test
    fun ipv6LoopbackCompressionRoundTrip() {
        val c = Cidr.parse("::/0")!!
        assertTrue(c.contains("fe80::1"))
        assertTrue(c.contains("2001:db8::1"))
        assertEquals("::/0", c.toString())
    }

    @Test
    fun ipv6EmbeddedIpv4Tail() {
        val c = Cidr.parse("::ffff:192.168.0.0/112")!!
        assertTrue(c.contains("::ffff:192.168.10.20"))
        assertFalse(c.contains("::ffff:10.0.0.1"))
    }

    @Test
    fun zoneIdIgnored() {
        val c = Cidr.parse("fe80::/10")!!
        assertTrue(c.contains("fe80::1%wlan0"))
    }

    @Test
    fun malformedSpecsAreNull() {
        assertNull(Cidr.parse(""))
        assertNull(Cidr.parse("10.0.0.0/33"))
        assertNull(Cidr.parse("10.0.0.0/-1"))
        assertNull(Cidr.parse("10.0.0.256/8"))
        assertNull(Cidr.parse("10.0.0/8"))
        assertNull(Cidr.parse("2001:db8::/129"))
        assertNull(Cidr.parse("hostname.local/24"))
        assertNull(Cidr.parse("1.2.3.4/8/9"))
    }

    @Test
    fun sixToFourStringFormatsCanonical() {
        val c = Cidr.parse("2001:0db8:0000:0000:0000:0000:0000:0000/32")
        assertNotNull(c)
        assertEquals("2001:db8::/32", c.toString())
    }
}
