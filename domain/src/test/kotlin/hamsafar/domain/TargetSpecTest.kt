package hamsafar.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TargetSpecTest {

    @Test
    fun bareIpv4IsHostRoute() {
        val t = assertNotNull(IpTarget.parse("1.2.3.4"))
        assertEquals("1.2.3.4/32", t.toString())
        assertTrue(t.matches("1.2.3.4", 443))
        assertFalse(t.matches("1.2.3.5", 443))
    }

    @Test
    fun ipv4WithPort() {
        val t = assertNotNull(IpTarget.parse("1.2.3.4:443"))
        assertEquals("1.2.3.4/32:443", t.toString())
        assertTrue(t.matches("1.2.3.4", 443))
        assertFalse(t.matches("1.2.3.4", 80))
    }

    @Test
    fun cidrWithRange() {
        val t = assertNotNull(IpTarget.parse("10.0.0.0/8:8000-8100"))
        assertTrue(t.matches("10.9.9.9", 8000))
        assertTrue(t.matches("10.0.0.1", 8100))
        assertFalse(t.matches("10.0.0.1", 8101))
        assertFalse(t.matches("11.0.0.1", 8000))
    }

    @Test
    fun ipv6NeedsBracketsForPort() {
        val t = assertNotNull(IpTarget.parse("[2001:db8::1]:443"))
        assertTrue(t.matches("2001:db8::1", 443))
        assertFalse(t.matches("2001:db8::2", 443))

        val v6 = assertNotNull(IpTarget.parse("2001:db8::/32"))
        assertTrue(v6.matches("2001:db8::5", 1))
        assertEquals("[2001:db8::/32]", v6.toString())
    }

    @Test
    fun rejectsMalformed() {
        assertNull(IpTarget.parse(""))
        assertNull(IpTarget.parse("1.2.3.4:"))
        assertNull(IpTarget.parse("1.2.3.4:abc"))
        assertNull(IpTarget.parse("1.2.3.4:0"))
        assertNull(IpTarget.parse("300.1.2.3"))
        assertNull(IpTarget.parse("example.com"))
        assertNull(IpTarget.parse("[2001:db8::1]x"))
    }

    @Test
    fun portRanges() {
        assertEquals(80..80, PortSpec.parseRange("80"))
        assertEquals(1000..2000, PortSpec.parseRange(" 1000 - 2000 "))
        assertNull(PortSpec.parseRange("2000-1000"))
        assertNull(PortSpec.parseRange("70000"))
    }

    @Test
    fun normalizeRoundTrips() {
        assertEquals("1.2.3.4/32:443", IpTarget.normalize(" 1.2.3.4:443 "))
        assertEquals("10.0.0.0/8:80-90", IpTarget.normalize("10.0.0.0/8:80-90"))
    }
}
