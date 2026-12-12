package hamsafar.domain.localsocks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class LanHttpCodecTest {

    @Test
    fun connectRequestParsesHostAndPort() {
        val req = HttpProxyCodec.parse(
            "CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\nUser-Agent: test\r\n\r\n"
        )
        assertNotNull(req)
        req!!
        assertTrue(req.isConnect)
        assertEquals("example.com", req.host)
        assertEquals(443, req.port)
        assertEquals("test", req.headers["user-agent"])
    }

    @Test
    fun connectWithoutPortUses443() {
        val req = HttpProxyCodec.parse("CONNECT example.com HTTP/1.1\r\n\r\n")
        assertEquals(443, req!!.port)
    }

    @Test
    fun absoluteFormPlainHttpIsRewrittenToOriginForm() {
        val req = HttpProxyCodec.parse(
            "GET http://neverssl.com/index.html?x=1 HTTP/1.1\r\nHost: neverssl.com\r\n\r\n"
        )
        req!!
        assertFalse(req.isConnect)
        assertEquals("neverssl.com", req.host)
        assertEquals(80, req.port)
        assertEquals("/index.html?x=1", req.path)
        val origin = req.originRequest()
        assertTrue(origin.startsWith("GET /index.html?x=1 HTTP/1.1\r\n"))
        assertTrue(origin.contains("Host: neverssl.com\r\n"))
        assertFalse(origin.contains("http://neverssl.com"))
    }

    @Test
    fun originFormUsesHostHeader() {
        val req = HttpProxyCodec.parse("GET /path HTTP/1.1\r\nHost: 192.168.43.1:8080\r\n\r\n")
        assertEquals("192.168.43.1", req!!.host)
        assertEquals(8080, req!!.port)
    }

    @Test
    fun proxyHeadersAreNotForwardedToOrigin() {
        val req = HttpProxyCodec.parse(
            "GET http://a.test/ HTTP/1.1\r\nHost: a.test\r\n" +
                "Proxy-Authorization: Basic x\r\nProxy-Connection: keep-alive\r\n\r\n"
        )
        val origin = req!!.originRequest()
        assertFalse(origin.contains("Proxy-Authorization"))
        assertFalse(origin.contains("Proxy-Connection"))
    }

    @Test
    fun basicAuthDecodes() {
        val value = "Basic " + Base64.getEncoder().encodeToString("shahrah:s3cret".toByteArray())
        assertEquals("shahrah" to "s3cret", HttpProxyCodec.basicAuth(value))
        assertNull(HttpProxyCodec.basicAuth("Bearer abc"))
        assertNull(HttpProxyCodec.basicAuth(null))
    }

    @Test
    fun hostPortForms() {
        assertEquals("h" to 80, HttpProxyCodec.parseHostPort("h", defaultPort = 80))
        assertEquals("h" to 8080, HttpProxyCodec.parseHostPort("h:8080"))
        assertEquals("::1" to 443, HttpProxyCodec.parseHostPort("[::1]"))
        assertEquals("::1" to 8443, HttpProxyCodec.parseHostPort("[::1]:8443"))
        assertNull(HttpProxyCodec.parseHostPort("h:0"))
        assertNull(HttpProxyCodec.parseHostPort("h:99999"))
        assertNull(HttpProxyCodec.parseHostPort(":80"))
    }

    @Test
    fun malformedBlocksReturnNull() {
        assertNull(HttpProxyCodec.parse(""))
        assertNull(HttpProxyCodec.parse("GARBAGE"))
        assertNull(HttpProxyCodec.parse("CONNECT  HTTP/1.1\r\n\r\n"))
        assertNull(HttpProxyCodec.parse("GET foo://x/ HTTP/1.1\r\n\r\n"))
    }

    @Test
    fun headerScanFindsTerminatorAndCapsSize() {
        val block = "GET / HTTP/1.1\r\nHost: a\r\n\r\n".toByteArray()
        val scan = HttpProxyCodec.scanHeaderEnd(block, block.size)
        assertTrue(scan is HttpProxyCodec.Scan.Complete)
        assertEquals(block.size, (scan as HttpProxyCodec.Scan.Complete).end)

        val partial = "GET / HTTP/1.1\r\nHost: a\r\n".toByteArray(Charsets.ISO_8859_1)
        assertTrue(HttpProxyCodec.scanHeaderEnd(partial, partial.size) is HttpProxyCodec.Scan.NeedMore)

        val huge = ByteArray(HttpProxyCodec.MAX_HEADER_BYTES) { 'a'.code.toByte() }
        assertTrue(HttpProxyCodec.scanHeaderEnd(huge, huge.size) is HttpProxyCodec.Scan.TooBig)
    }

    @Test
    fun responsesAreWellFormed() {
        val s = String(HttpProxyCodec.connectEstablished(), Charsets.US_ASCII)
        assertTrue(s.startsWith("HTTP/1.1 200"))
        val r = String(HttpProxyCodec.proxyAuthRequired(), Charsets.US_ASCII)
        assertTrue(r.startsWith("HTTP/1.1 407"))
        assertTrue(r.contains("Proxy-Authenticate: Basic realm=\"Shahrah\""))
    }
}

class LanAllowListTest {

    @Test
    fun privateRangesAllowedByDefault() {
        val list = LanAllowList(allowPrivate = true, extraCidrs = emptyList())
        assertTrue(list.allows("192.168.43.7"))
        assertTrue(list.allows("10.0.0.5"))
        assertTrue(list.allows("172.20.10.3"))
        assertTrue(list.allows("100.64.1.2"))
    }

    @Test
    fun publicAddressRefusedWhenPrivateOnly() {
        val list = LanAllowList(allowPrivate = true, extraCidrs = emptyList())
        assertFalse(list.allows("8.8.8.8"))
        assertFalse(list.allows("203.0.113.9"))
    }

    @Test
    fun extraCidrIsAccepted() {
        val list = LanAllowList(allowPrivate = true, extraCidrs = listOf("203.0.113.0/24"))
        assertTrue(list.allows("203.0.113.9"))
        assertFalse(list.allows("203.0.114.9"))
    }

    @Test
    fun allowPrivateOffMeansAnyReachableSource() {
        val list = LanAllowList(allowPrivate = false, extraCidrs = emptyList())
        assertTrue(list.allows("8.8.8.8"))
    }

    @Test
    fun generatedPasswordIsLongAndVaried() {
        val a = LanAllowList.generatePassword()
        val b = LanAllowList.generatePassword()
        assertEquals(16, a.length)
        assertTrue(a != b)
        assertTrue(a.all { it.isLetterOrDigit() })
    }
}
