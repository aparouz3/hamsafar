package hamsafar.domain.net

import hamsafar.domain.ProxyProfile
import hamsafar.domain.ProxyType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class ProxyDialersTest {

    private val proxy = ProxyProfile(id = "p1", name = "t", type = ProxyType.SOCKS5, host = "127.0.0.1", port = 1080)

    private fun proxyWithAuth() = proxy.copy(username = "u", password = "pw")

    // ---- SOCKS5 ----

    @Test
    fun socks5NoAuthHandshakeDomain() {
        val out = ByteArrayOutputStream()
        val domain = "example.com".toByteArray()
        val replies = byteArrayOf(0x05, 0x00, 0x05, 0x00, 0x00, 0x03, domain.size.toByte()) +
            domain + byteArrayOf(0x12, 0x34)
        val input = ByteArrayInputStream(replies)
        Socks5.handshake(input, out, proxy, "example.com", 443)
        assertArrayEquals(byteArrayOf(5, 1, 0), out.toByteArray().copyOfRange(0, 3))
        val req = out.toByteArray().copyOfRange(3, out.size())
        // [5,1,0, ATYP=3, len, ...domain, 0x01,0xBB]
        assertEquals(5, req[0].toInt())
        assertEquals(1, req[1].toInt())
        assertEquals(0, req[2].toInt())
        assertEquals(3, req[3].toInt())
        assertEquals("example.com".length, req[4].toInt())
        assertEquals(1, req[req.size - 2].toInt())
        assertEquals(0xBB, req[req.size - 1].toInt() and 0xFF)
    }

    @Test
    fun socks5Ipv4Atyp() {
        val out = ByteArrayOutputStream()
        Socks5.sendConnect(out, "93.184.216.34", 80)
        val b = out.toByteArray()
        assertEquals(10, b.size)
        assertEquals(1, b[3].toInt())
        assertArrayEquals(byteArrayOf(93, -72, -40, 34), b.copyOfRange(4, 8))
    }

    @Test
    fun socks5AuthFlow() {
        val out = ByteArrayOutputStream()
        val input = ByteArrayInputStream(
            byteArrayOf(
                0x05, 0x02, // choose userpass
                0x01, 0x00, // auth ok
                0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0 // connect reply, ATYP ipv4
            )
        )
        Socks5.handshake(input, out, proxyWithAuth(), "example.com", 443)
        val b = out.toByteArray()
        assertArrayEquals(byteArrayOf(5, 1, 2), b.copyOfRange(0, 3))
        // [1, 1,'u', 2,'p','w']
        assertArrayEquals(byteArrayOf(1, 1, 'u'.code.toByte(), 2, 'p'.code.toByte(), 'w'.code.toByte()), b.copyOfRange(3, 9))
    }

    @Test
    fun socks5Rejected() {
        val input = ByteArrayInputStream(byteArrayOf(0x05, 0x05 /*methodVersion junk? method 5*/, 0))
        try {
            Socks5.handshake(input, ByteArrayOutputStream(), proxy, "example.com", 443)
            fail("expected ProxyDialException")
        } catch (e: ProxyDialException) {
            assertEquals(true, e.message!!.contains("5"))
        }
    }

    @Test
    fun socks5ConnectRefused() {
        val input = ByteArrayInputStream(byteArrayOf(0x05, 0x00, 0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
        try {
            Socks5.handshake(input, ByteArrayOutputStream(), proxy, "example.com", 443)
            fail("expected ProxyDialException")
        } catch (e: ProxyDialException) {
            assertEquals(true, e.message!!.contains("refused"))
        }
    }

    // ---- HTTP CONNECT ----

    @Test
    fun httpConnect200() {
        val out = ByteArrayOutputStream()
        val input = ByteArrayInputStream("HTTP/1.1 200 Connection Established\r\n\r\nOK".toByteArray())
        HttpConnect.connect(input, out, proxy, "example.com", 443)
        val req = String(out.toByteArray(), Charsets.ISO_8859_1)
        assertEquals(true, req.startsWith("CONNECT example.com:443 HTTP/1.1\r\n"))
        assertEquals(true, req.contains("Host: example.com:443\r\n"))
        // payload after headers must remain unread
        assertEquals('O'.code, input.read())
    }

    @Test
    fun httpConnect407() {
        val input = ByteArrayInputStream("HTTP/1.1 407 Proxy Authentication Required\r\n\r\n".toByteArray())
        try {
            HttpConnect.connect(input, ByteArrayOutputStream(), proxyWithAuth(), "example.com", 443)
            fail("expected ProxyDialException")
        } catch (e: ProxyDialException) {
            assertEquals(true, e.message!!.contains("407"))
        }
    }

    @Test
    fun httpConnectAuthHeaderSent() {
        val out = ByteArrayOutputStream()
        val input = ByteArrayInputStream("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
        HttpConnect.connect(input, out, proxyWithAuth(), "example.com", 443)
        val req = String(out.toByteArray(), Charsets.ISO_8859_1)
        // base64("u:pw") = dTpwdw==
        assertEquals(true, req.contains("Proxy-Authorization: Basic dTpwdw==\r\n"))
    }
}
