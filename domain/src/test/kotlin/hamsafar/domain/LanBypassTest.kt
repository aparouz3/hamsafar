package hamsafar.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanBypassTest {

    @Test
    fun entriesCoverPrivateAndLinkLocalRanges() {
        val targets = LanBypass.entries().flatMap { it.targets }
        assertTrue("10.0.0.0/8" in targets)
        assertTrue("192.168.0.0/16" in targets)
        assertTrue("172.16.0.0/12" in targets)
        assertTrue("169.254.0.0/16" in targets)
    }

    @Test
    fun eachEntryHasSingleTarget() {
        LanBypass.entries().forEach { assertEquals(1, it.targets.size) }
        assertEquals(LanBypass.RANGES.size, LanBypass.entries().size)
    }
}
