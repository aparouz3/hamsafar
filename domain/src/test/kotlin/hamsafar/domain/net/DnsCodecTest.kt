package hamsafar.domain.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsCodecTest {

    private fun query(name: String, type: Int = DnsCodec.TYPE_A): ByteArray =
        DnsCodec.buildQuery(0x1234, name, type)

    @Test
    fun parseSimpleQuery() {
        val q = DnsCodec.parseQuery(query("example.com", DnsCodec.TYPE_A), 0, 37)
        assertEquals(0x1234, q!!.id)
        assertEquals("example.com", q.name)
        assertEquals(DnsCodec.TYPE_A, q.type)
        assertEquals(DnsCodec.CLASS_IN, q.qclass)
    }

    @Test
    fun answerCarriesFakeIp() {
        val raw = query("ads.example.org")
        val q = DnsCodec.parseQuery(raw, 0, raw.size)!!
        val resp = DnsCodec.buildResponse(raw, raw.size, q, "198.18.1.7", 42)
        // header
        assertEquals(0x1234, IpPacket.u16(resp, 0))
        val flags = IpPacket.u16(resp, 2)
        assertEquals(1, flags ushr 15) // QR
        assertEquals(1, (flags ushr 10) and 1) // AA
        assertEquals(1, (flags ushr 7) and 1) // RA
        assertEquals(1, IpPacket.u16(resp, 4)) // qdcount echoed
        assertEquals(1, IpPacket.u16(resp, 6)) // ancount
        // question echoed
        assertEquals("ads.example.org", DnsCodec.decodeName(resp, 12, resp.size)!!.first)
        // answer: pointer c00c, type A, ttl, rdata 198.18.1.7
        val ans = 12 + (q.endOffset - 12)
        assertEquals(0xC0, resp[ans].toInt() and 0xFF)
        assertEquals(12, resp[ans + 1].toInt() and 0xFF)
        assertEquals(DnsCodec.TYPE_A, IpPacket.u16(resp, ans + 2))
        assertEquals(42, IpPacket.u32(resp, ans + 6))
        assertEquals(4, IpPacket.u16(resp, ans + 10))
        assertEquals("198.18.1.7", IpPacket.ipv4String(resp, ans + 12))
    }

    @Test
    fun nullIpMeansEmptyNoerror() {
        val raw = query("v6only.example", DnsCodec.TYPE_AAAA)
        val q = DnsCodec.parseQuery(raw, 0, raw.size)!!
        val resp = DnsCodec.buildResponse(raw, raw.size, q, null, 60)
        assertEquals(0, IpPacket.u16(resp, 6))
        assertEquals(0, IpPacket.u16(resp, 2) and 0x0F) // rcode NOERROR
    }

    @Test
    fun errorResponseKeepsId() {
        val raw = query("weird.example", 65 /* HTTPS RR */)
        val q = DnsCodec.parseQuery(raw, 0, raw.size)!!
        val resp = DnsCodec.buildError(raw, raw.size, q, DnsCodec.RCODE_NOTIMP)
        assertEquals(0x1234, IpPacket.u16(resp, 0))
        assertEquals(DnsCodec.RCODE_NOTIMP, IpPacket.u16(resp, 2) and 0x0F)
        assertEquals(0, IpPacket.u16(resp, 6))
    }

    @Test
    fun rejectsResponsesAndTruncated() {
        val raw = query("example.com")
        val resp = raw.copyOf()
        resp[2] = 0x81.toByte() // QR bit
        assertNull(DnsCodec.parseQuery(resp, 0, resp.size))
        assertNull(DnsCodec.parseQuery(raw, 0, 11))
        assertNull(DnsCodec.parseQuery(raw, 0, raw.size - 2))
    }

    @Test
    fun compressedNameDecodes() {
        // build a fake response with compressed question name
        val base = query("a.example")
        val buf = base.copyOf(base.size + 4)
        // append pointer to offset 12 at the end
        buf[base.size] = 0xC0.toByte()
        buf[base.size + 1] = 0x0C
        val decoded = DnsCodec.decodeName(buf, base.size, buf.size)
        assertEquals("a.example", decoded!!.first)
        assertTrue(decoded.second == base.size + 2)
    }
}
