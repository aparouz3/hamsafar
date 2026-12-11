package hamsafar.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PingStatsTest {

    @Test
    fun medianOfOddAndEvenLists() {
        assertEquals(2L, median(listOf(3L, 2L, 1L)))
        assertEquals(20L, median(listOf(30L, 10L)))
        assertNull(median(emptyList()))
    }

    @Test
    fun resultAggregatesOnlySuccessfulSamples() {
        val result = PingResult(
            samples = listOf(
                PingSample(reachableMs = 5, setupMs = 10, responseMs = 20),
                PingSample(reachableMs = 7, setupMs = 12, responseMs = 22),
                PingSample(reachableMs = 6, setupMs = 14, responseMs = 24)
            ),
            testedAtEpochMs = 0
        )
        assertEquals(6L, result.reachabilityMs)
        assertEquals(12L, result.setupMs)
        assertEquals(22L, result.responseMs)
        assertEquals(34L, result.viaProxyMs)
        assertEquals(null, result.failure)
    }

    @Test
    fun failureIsReportedAndBreaksOk() {
        val result = PingResult(
            samples = listOf(PingSample(failure = PingFailure.TIMEOUT)),
            testedAtEpochMs = 0
        )
        assertEquals(PingFailure.TIMEOUT, result.failure)
        assertNull(result.viaProxyMs)
        assertEquals(false, result.ok)
    }

    @Test
    fun partialSuccessStillReportsMedian() {
        val result = PingResult(
            samples = listOf(
                PingSample(failure = PingFailure.TIMEOUT),
                PingSample(setupMs = 10, responseMs = 30),
                PingSample(setupMs = 14, responseMs = 34)
            ),
            testedAtEpochMs = 0
        )
        assertEquals(12L, result.setupMs)
        assertEquals(32L, result.responseMs)
    }

    @Test
    fun viaProxyMsNullWhenOneLegMissing() {
        assertEquals(null, PingSample(setupMs = 5).viaProxyMs)
    }
}
