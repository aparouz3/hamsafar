package hamsafar.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PortSetTest {

    @Test
    fun singlePorts() {
        val set = PortSet.parse(listOf("443", "80"))!!
        assertTrue(set.contains(443))
        assertTrue(set.contains(80))
        assertFalse(set.contains(4430))
    }

    @Test
    fun rangesAreInclusive() {
        val set = PortSet.parse(listOf("8000-8100"))!!
        assertTrue(set.contains(8000))
        assertTrue(set.contains(8100))
        assertFalse(set.contains(7999))
        assertFalse(set.contains(8101))
    }

    @Test
    fun mixedSpecs() {
        val set = PortSet.parse(listOf("22", "8000-8100", "443"))!!
        assertTrue(set.contains(22))
        assertTrue(set.contains(8050))
        assertTrue(set.contains(443))
    }

    @Test
    fun invalidSpecs() {
        assertNull(PortSet.parse(emptyList()))
        assertNull(PortSet.parse(listOf("")))
        assertNull(PortSet.parse(listOf("abc")))
        assertNull(PortSet.parse(listOf("0")))
        assertNull(PortSet.parse(listOf("65536")))
        assertNull(PortSet.parse(listOf("100-50")))
        assertNull(PortSet.parse(listOf("80-")))
        assertNull(PortSet.parse(listOf("-80")))
        assertNull(PortSet.parse(listOf("80, 90"))) // comma form handled by splitting before parse
    }

    @Test
    fun toStringRoundTrip() {
        val set = PortSet.parse(listOf("443", "8000-8100"))!!
        assertEquals("443,8000-8100", set.toString())
    }
}
