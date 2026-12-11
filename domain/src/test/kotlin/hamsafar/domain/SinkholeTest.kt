package hamsafar.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SinkholeTest {

    private val sinkhole = Sinkhole()

    @Test
    fun defaultRangeCoversIranianSinkhole() {
        assertTrue(sinkhole.isSuspect("10.10.34.36"))
        assertTrue(sinkhole.isSuspect("10.10.34.34"))
        assertFalse(sinkhole.isSuspect("10.10.35.36"))
        assertFalse(sinkhole.isSuspect("10.0.0.1"))
        assertFalse(sinkhole.isSuspect("8.8.8.8"))
    }

    @Test
    fun customRangesReplaceDefault() {
        val s = Sinkhole(listOf("203.0.113.0/24"))
        assertTrue(s.isSuspect("203.0.113.9"))
        assertFalse(s.isSuspect("10.10.34.36"))
    }

    @Test
    fun malformedRangesAreIgnored() {
        val s = Sinkhole(listOf("not-a-cidr", "", "10.10.34.0/24"))
        assertTrue(s.isSuspect("10.10.34.36"))
    }

    @Test
    fun publicDomainOnPrivateAnswerIsPoisoned() {
        assertTrue(Sinkhole.isPoisonedAnswer("youtube.com", "10.10.34.36"))
        assertTrue(Sinkhole.isPoisonedAnswer("x.com", "127.0.0.1"))
        assertTrue(Sinkhole.isPoisonedAnswer("api.whatsapp.net", "100.64.1.1"))
        assertTrue(Sinkhole.isPoisonedAnswer("www.youtube.com", "192.168.1.1"))
        assertFalse(Sinkhole.isPoisonedAnswer("youtube.com", "142.250.185.14"))
        assertFalse(Sinkhole.isPoisonedAnswer(null, "10.10.34.36"))
    }

    @Test
    fun privateNamesMayResolvePrivately() {
        assertFalse(Sinkhole.isPoisonedAnswer("router.lan", "192.168.1.1"))
        assertFalse(Sinkhole.isPoisonedAnswer("printer.local", "192.168.1.9"))
        assertFalse(Sinkhole.isPoisonedAnswer("intranet", "10.0.0.5"))
    }

    @Test
    fun ipLiteralsAreNotPublicDomains() {
        assertFalse(Sinkhole.isPublicDomain("8.8.8.8"))
        assertTrue(Sinkhole.isPublicDomain("example.com"))
        assertFalse(Sinkhole.isPublicDomain(""))
    }

    @Test
    fun privateAndBogonDetection() {
        assertTrue(Sinkhole.isPrivateOrBogon("10.1.2.3"))
        assertTrue(Sinkhole.isPrivateOrBogon("172.16.5.5"))
        assertTrue(Sinkhole.isPrivateOrBogon("169.254.1.1"))
        assertFalse(Sinkhole.isPrivateOrBogon("8.8.8.8"))
        assertFalse(Sinkhole.isPrivateOrBogon("203.0.113.7"))
    }

    @Test
    fun ipv6SinkholeIsRecognised() {
        // The AAAA answer seen on the device: 10.10.34.36 glued into a prefix.
        assertTrue(sinkhole.isSuspectV6("2001:4188:2:600:10:10:34:36"))
        assertFalse(sinkhole.isSuspectV6("2a00:1450:4001:c25::64"))
        assertFalse(sinkhole.isSuspectV6("10.10.34.36"))
    }

    @Test
    fun embeddedV4Extraction() {
        assertTrue(
            Sinkhole.embeddedV4Candidates("2001:4188:2:600:10:10:34:36").contains("10.10.34.36")
        )
        assertEquals(listOf("1.2.3.4"), Sinkhole.embeddedV4Candidates("::ffff:1.2.3.4"))
        assertTrue(Sinkhole.embeddedV4Candidates("8.8.8.8").isEmpty())
        assertTrue(Sinkhole.embeddedV4Candidates("2a00:1450:4001:c25::64").isEmpty())
    }

    @Test
    fun poisonedAaaaAnswerIsCaught() {
        assertTrue(Sinkhole.isPoisonedAnswer("youtubei.googleapis.com", "2001:4188:2:600:10:10:34:36"))
        assertFalse(Sinkhole.isPoisonedAnswer("youtube.com", "2a00:1450:4001:c25::64"))
    }
}