package hamsafar.domain.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpHostTest {

    @Test
    fun findsHost() {
        val req = "GET / HTTP/1.1\r\nHost: example.com\r\nUser-Agent: test\r\n\r\n".toByteArray(Charsets.US_ASCII)
        val r = HttpHost.parse(req, req.size)
        assertTrue("got $r", r is HttpHost.Result.Found)
        assertEquals("example.com", (r as HttpHost.Result.Found).host)
    }

    @Test
    fun hostCaseInsensitiveAndStripsPort() {
        val req = "POST /x HTTP/1.0\r\nhOsT: Example.COM:8080\r\n\r\n".toByteArray(Charsets.US_ASCII)
        val r = HttpHost.parse(req, req.size)
        assertTrue("got $r", r is HttpHost.Result.Found)
        assertEquals("example.com", (r as HttpHost.Result.Found).host)
    }

    @Test
    fun splitRequestIsIncomplete() {
        val req = "GET / HTTP/1.1\r\nHo".toByteArray(Charsets.US_ASCII)
        val r = HttpHost.parse(req, req.size)
        assertTrue("got $r", r is HttpHost.Result.Incomplete)
    }

    @Test
    fun tlsIsNotHttp() {
        val req = byteArrayOf(0x16, 0x03, 0x01, 0x00, 0x00)
        val r = HttpHost.parse(req, req.size)
        assertTrue("got $r", r is HttpHost.Result.NotHttp)
    }

    @Test
    fun randomBytesNotHttp() {
        val req = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05)
        val r = HttpHost.parse(req, req.size)
        assertTrue("got $r", r is HttpHost.Result.NotHttp)
    }

    @Test
    fun noHostLineInCompleteHeadersIsNotHttp() {
        val req = "GET / HTTP/1.1\r\nUser-Agent: test\r\n\r\n".toByteArray(Charsets.US_ASCII)
        val r = HttpHost.parse(req, req.size)
        assertTrue("got $r", r is HttpHost.Result.NotHttp)
    }
}
