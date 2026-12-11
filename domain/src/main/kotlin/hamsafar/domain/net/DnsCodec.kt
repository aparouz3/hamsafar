package hamsafar.domain.net

import java.io.ByteArrayOutputStream
import java.net.InetAddress

/**
 * DNS wire-format subset needed for fake-IP mode.
 *
 * We only parse a single-question query and build a response that carries
 * A records (from the fake pool) or an empty NOERROR answer for AAAA and
 * everything else, which makes resolvers fall back to A. No recursion, no
 * EDNS parsing; a query with more than one question is refused (FORMERR).
 */
object DnsCodec {

    const val TYPE_A = 1
    const val TYPE_AAAA = 28
    const val CLASS_IN = 1

    const val RCODE_NOERROR = 0
    const val RCODE_FORMERR = 1
    const val RCODE_NOTIMP = 4

    /** A parsed query. [name] is normalized (lowercase, no trailing dot). */
    data class Query(val id: Int, val name: String, val type: Int, val qclass: Int, val endOffset: Int)

    fun parseQuery(buf: ByteArray, offset: Int, length: Int): Query? {
        if (length < 12) return null
        val flags = IpPacket.u16(buf, offset + 2)
        if (flags ushr 15 != 0) return null // QR=1: not a query
        val qdcount = IpPacket.u16(buf, offset + 4)
        if (qdcount < 1) return null
        val id = IpPacket.u16(buf, offset)
        var pos = offset + 12
        val end = offset + length

        val name = decodeName(buf, pos, end) ?: return null
        pos = name.second
        if (pos + 4 > end) return null
        val qtype = IpPacket.u16(buf, pos)
        val qclass = IpPacket.u16(buf, pos + 2)
        pos += 4
        return Query(id, name.first, qtype, qclass, pos)
    }

    /**
     * Builds a response to [query] (the raw bytes, [length] valid) with one
     * A record pointing at [ipv4], or zero records when [ipv4] is null.
     * The question section is echoed verbatim and answers use a compression
     * pointer to offset 12.
     */
    fun buildResponse(
        query: ByteArray,
        length: Int,
        q: Query,
        ipv4: String?,
        ttlSec: Int
    ): ByteArray {
        val questionLen = q.endOffset - 12
        val answerLen = if (ipv4 != null) 16 else 0 // 2 name ptr + 2 type + 2 class + 4 ttl + 2 rdlen + 4 addr
        val out = ByteArray(12 + questionLen + answerLen)
        val inFlags = IpPacket.u16(query, 2)
        val rd = inFlags and 0x0100
        // QR=1, AA=1, RD echoed, RA=1, rcode=0
        var flags = 0x8000 or 0x0400 or rd or 0x0080
        flags = flags and 0x000F.inv() or RCODE_NOERROR
        IpPacket.put16(out, 0, q.id)
        IpPacket.put16(out, 2, flags)
        IpPacket.put16(out, 4, 1) // qdcount
        IpPacket.put16(out, 6, if (ipv4 != null) 1 else 0) // ancount
        IpPacket.put16(out, 8, 0)
        IpPacket.put16(out, 10, 0)
        System.arraycopy(query, 12, out, 12, questionLen)
        if (ipv4 != null) {
            var o = 12 + questionLen
            out[o++] = 0xC0.toByte()
            out[o++] = 0x0C // pointer to offset 12 (the question name)
            IpPacket.put16(out, o, TYPE_A); o += 2
            IpPacket.put16(out, o, CLASS_IN); o += 2
            IpPacket.put32(out, o, ttlSec); o += 4
            IpPacket.put16(out, o, 4); o += 2
            System.arraycopy(IpPacket.ipv4Bytes(ipv4), 0, out, o, 4)
        }
        return out
    }

    /** Error response with no answers (e.g. NOTIMP for exotic qtypes). */
    fun buildError(query: ByteArray, length: Int, q: Query?, rcode: Int): ByteArray {
        val questionLen = if (q != null) q.endOffset - 12 else 0
        val out = ByteArray(12 + questionLen)
        val id = if (q != null) q.id else IpPacket.u16(query, 0)
        val inFlags = IpPacket.u16(query, 2)
        val rd = inFlags and 0x0100
        val flags = (0x8000 or 0x0400 or rd or 0x0080) and 0x000F.inv() or (rcode and 0x0F)
        IpPacket.put16(out, 0, id)
        IpPacket.put16(out, 2, flags)
        IpPacket.put16(out, 4, if (q != null) 1 else 0)
        IpPacket.put16(out, 6, 0)
        IpPacket.put16(out, 8, 0)
        IpPacket.put16(out, 10, 0)
        if (q != null) System.arraycopy(query, 12, out, 12, questionLen)
        return out
    }

    /**
     * Decodes a (possibly compressed) name starting at [pos].
     * Returns the normalized name and the offset just past it in the
     * original position (not past the pointer target).
     */
    fun decodeName(buf: ByteArray, pos: Int, end: Int): Pair<String, Int>? {
        val labels = ArrayList<String>()
        var p = pos
        var jumped = false
        var next = -1
        var hops = 0
        while (p < end) {
            val len = buf[p].toInt() and 0xFF
            when {
                len == 0 -> {
                    p += 1
                    if (!jumped) next = p
                    return if (labels.isEmpty()) Pair("", next) else Pair(labels.joinToString(".").lowercase(), next)
                }
                len and 0xC0 == 0xC0 -> {
                    if (p + 1 >= end) return null
                    val target = ((len and 0x3F) shl 8) or (buf[p + 1].toInt() and 0xFF)
                    if (!jumped) next = p + 2
                    jumped = true
                    p = target
                    hops++
                    if (hops > 8) return null
                }
                len and 0xC0 != 0 -> return null
                else -> {
                    if (p + 1 + len > end) return null
                    labels.add(String(buf, p + 1, len, Charsets.ISO_8859_1))
                    p += 1 + len
                    if (labels.size > 127) return null
                }
            }
        }
        return null
    }

    /**
     * Extracts address records from a response packet: A records as dotted
     * quads, AAAA records as compressed IPv6 text. Malformed tails are
     * ignored, never thrown — a truncated answer is worth whatever it holds.
     */
    fun parseIps(buf: ByteArray, length: Int): List<String> {
        if (length < 12) return emptyList()
        var pos = 12
        var i = 0
        val qdCount = IpPacket.u16(buf, 4)
        while (i < qdCount) {
            val q = decodeName(buf, pos, length) ?: return emptyList()
            pos = q.second + 4
            if (pos > length) return emptyList()
            i++
        }
        val anCount = IpPacket.u16(buf, 6)
        val out = ArrayList<String>(anCount)
        i = 0
        while (i < anCount) {
            val name = decodeName(buf, pos, length) ?: break
            pos = name.second
            if (pos + 10 > length) break
            val type = IpPacket.u16(buf, pos)
            val rclass = IpPacket.u16(buf, pos + 2)
            val rdlen = IpPacket.u16(buf, pos + 8)
            pos += 10
            if (pos + rdlen > length) break
            if (rclass == CLASS_IN) {
                if (type == TYPE_A && rdlen == 4) {
                    out += IpPacket.ipv4String(buf, pos)
                } else if (type == TYPE_AAAA && rdlen == 16) {
                    runCatching { InetAddress.getByAddress(buf.copyOfRange(pos, pos + 16)).hostAddress }
                        .getOrNull()?.let { out += it }
                }
            }
            pos += rdlen
            i++
        }
        return out
    }

    /** Serializes a query packet; test helper and ROUTED-mode relay helper. */
    fun buildQuery(id: Int, name: String, type: Int): ByteArray {
        val out = ByteArrayOutputStream()
        fun w16(v: Int) {
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        w16(id)
        w16(0x0100) // RD
        w16(1)
        w16(0)
        w16(0)
        w16(0)
        for (label in name.trimEnd('.').split('.')) {
            out.write(label.length)
            out.write(label.toByteArray(Charsets.ISO_8859_1))
        }
        out.write(0)
        w16(type)
        w16(CLASS_IN)
        return out.toByteArray()
    }
}
