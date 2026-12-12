package hamsafar.domain.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TlsSniTest {

    /** Builds a minimal TLS 1.2 ClientHello carrying only server_name. */
    private fun hello(host: String, extraExt: Boolean = true): ByteArray {
        val out = mutableListOf<Int>()
        fun u8(v: Int) = out.add(v and 0xFF)
        fun u16(v: Int) { u8(v ushr 8); u8(v) }
        fun u24(v: Int) { u8(v ushr 16); u8(v ushr 8); u8(v) }
        val name = host.toByteArray(Charsets.US_ASCII)

        val sniExt = mutableListOf<Int>()
        fun extU16(v: Int) { sniExt.add((v ushr 8) and 0xFF); sniExt.add(v and 0xFF) }
        extU16(2 + 1 + 2 + name.size) // server_name_list length
        sniExt.add(0) // host_name type
        extU16(name.size)
        name.forEach { sniExt.add(it.toInt() and 0xFF) }

        val exts = mutableListOf<Int>()
        fun extsU16(v: Int) { exts.add((v ushr 8) and 0xFF); exts.add(v and 0xFF) }
        if (extraExt) { // supported_versions style filler so SNI is not first
            extsU16(0x002b); extsU16(3); exts.add(0x02); exts.add(0x03); exts.add(0x04)
        }
        extsU16(0x0000); extsU16(sniExt.size); exts.addAll(sniExt)

        val body = mutableListOf<Int>()
        body.add(0x03); body.add(0x03) // client_version
        repeat(32) { body.add(0x11) } // random
        body.add(0) // session id len
        body.add(0x00); body.add(0x02); body.add(0x13); body.add(0x01) // cipher suites
        body.add(1); body.add(0) // compression
        body.add((exts.size ushr 8) and 0xFF); body.add(exts.size and 0xFF)
        body.addAll(exts)

        u8(0x16); u16(0x0301); u16(body.size + 4)
        u8(0x01); u24(body.size)
        out.addAll(body)
        return out.map { it.toByte() }.toByteArray()
    }

    @Test
    fun findsServerName() {
        val bytes = hello("www.youtube.com")
        val r = TlsSni.parse(bytes, bytes.size)
        assertTrue("got $r", r is TlsSni.Result.Found)
        assertEquals("www.youtube.com", (r as TlsSni.Result.Found).name)
    }

    @Test
    fun lowercasesName() {
        val bytes = hello("X.COM")
        val r = TlsSni.parse(bytes, bytes.size)
        assertEquals("x.com", (r as TlsSni.Result.Found).name)
    }

    @Test
    fun partialInputIsIncomplete() {
        val bytes = hello("www.youtube.com")
        val r = TlsSni.parse(bytes, 20)
        assertTrue("got $r", r is TlsSni.Result.Incomplete)
    }

    @Test
    fun nonTlsIsRejected() {
        val bytes = "GET / HTTP/1.1\r\nHost: example.com\r\n".toByteArray()
        val r = TlsSni.parse(bytes, bytes.size)
        assertTrue("got $r", r is TlsSni.Result.NotTls)
    }

    /** hello() plus extra extensions: optional ECH (0xFE0D) and raw padding bytes. */
    private fun helloWithExtras(host: String, ech: Boolean, padding: Int): ByteArray {
        val name = host.toByteArray(Charsets.US_ASCII)
        val sniExt = mutableListOf<Int>()
        fun e16(v: Int) { sniExt.add((v ushr 8) and 0xFF); sniExt.add(v and 0xFF) }
        e16(2 + 1 + 2 + name.size)
        sniExt.add(0)
        e16(name.size)
        name.forEach { sniExt.add(it.toInt() and 0xFF) }

        val exts = mutableListOf<Int>()
        fun x16(v: Int) { exts.add((v ushr 8) and 0xFF); exts.add(v and 0xFF) }
        x16(0x0000); x16(sniExt.size); exts.addAll(sniExt) // server_name first
        if (ech) { // encrypted_client_hello: type + length + dummy body
            x16(0xFE0D); x16(8); repeat(8) { exts.add(0x00) }
        }
        if (padding > 0) { // padding extension after ECH
            x16(0x0015); x16(padding); repeat(padding) { exts.add(0x00) }
        }

        val body = mutableListOf<Int>()
        body.add(0x03); body.add(0x03)
        repeat(32) { body.add(0x22) }
        body.add(0)
        body.add(0x00); body.add(0x02); body.add(0x13); body.add(0x01)
        body.add(1); body.add(0)
        body.add((exts.size ushr 8) and 0xFF); body.add(exts.size and 0xFF)
        body.addAll(exts)

        val out = mutableListOf<Int>()
        fun u8(v: Int) = out.add(v and 0xFF)
        u8(0x16); u8(0x03); u8(0x01); u8((body.size + 4) ushr 8); u8((body.size + 4) and 0xFF)
        u8(0x01); u8((body.size ushr 16) and 0xFF); u8((body.size ushr 8) and 0xFF); u8(body.size and 0xFF)
        out.addAll(body)
        return out.map { it.toByte() }.toByteArray()
    }

    @Test
    fun echExtensionIsFlagged() {
        val bytes = helloWithExtras("cloudflare-ech.com", ech = true, padding = 0)
        val r = TlsSni.parse(bytes, bytes.size)
        assertTrue("got $r", r is TlsSni.Result.Found)
        r as TlsSni.Result.Found
        assertEquals("cloudflare-ech.com", r.name)
        assertTrue("ech flag", r.ech)
    }

    @Test
    fun noEchMeansUntrustedOuterNameFalse() {
        val bytes = helloWithExtras("www.youtube.com", ech = false, padding = 0)
        val r = TlsSni.parse(bytes, bytes.size) as TlsSni.Result.Found
        assertEquals("www.youtube.com", r.name)
        assertTrue(!r.ech)
    }

    @Test
    fun oversizedPostQuantumHelloStillParses() {
        // >1400-byte hello (large key share + padding) must still yield SNI.
        val bytes = helloWithExtras("claude.ai", ech = false, padding = 1500)
        assertTrue("size ${bytes.size}", bytes.size > 1400)
        val r = TlsSni.parse(bytes, bytes.size) as TlsSni.Result.Found
        assertEquals("claude.ai", r.name)
    }

    @Test
    fun splitHelloIsIncompleteUntilLastByte() {
        val bytes = helloWithExtras("chatgpt.com", ech = false, padding = 100)
        // Any prefix without the full extension block must not guess a name.
        for (cut in intArrayOf(5, 43, bytes.size / 2, bytes.size - 1)) {
            val r = TlsSni.parse(bytes, cut)
            assertTrue("cut=$cut got $r", r is TlsSni.Result.Incomplete)
        }
        val full = TlsSni.parse(bytes, bytes.size)
        assertTrue("full got $full", full is TlsSni.Result.Found)
    }
}
