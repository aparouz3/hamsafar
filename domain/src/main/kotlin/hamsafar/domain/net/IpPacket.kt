package hamsafar.domain.net

/**
 * IPv4 packet parsing and building for the TUN data plane.
 *
 * Deliberately IPv4-only: the VPN builder adds a single IPv4 address and a
 * 0.0.0.0/0 route, so no IPv6 traffic enters the tunnel. Extending to IPv6
 * means adding v6 builders here plus a v6 route in the service.
 *
 * No Android imports and no name resolution; every address handled here is a
 * literal string already.
 */
object IpPacket {

    const val VERSION = 4
    const val HEADER_LEN = 20
    const val TCP_HEADER_LEN = 20
    const val UDP_HEADER_LEN = 8

    const val PROTO_ICMP = 1
    const val PROTO_TCP = 6
    const val PROTO_UDP = 17

    const val FLAG_FIN = 0x01
    const val FLAG_SYN = 0x02
    const val FLAG_RST = 0x04
    const val FLAG_PSH = 0x08
    const val FLAG_ACK = 0x10

    /** A parsed IPv4 packet; [buf] is the original read buffer, not a copy. */
    class Parsed(
        val srcIp: String,
        val dstIp: String,
        val protocol: Int,
        val ttl: Int,
        val buf: ByteArray,
        val payloadOffset: Int,
        val payloadLength: Int
    )

    class Tcp(
        val srcPort: Int,
        val dstPort: Int,
        val seq: Int,
        val ackNum: Int,
        val flags: Int,
        val window: Int,
        val payloadOffset: Int,
        val payloadLength: Int,
        /** TCP options bytes (kind/length/value), empty for a plain header. */
        val options: ByteArray = ByteArray(0)
    ) {
        val syn: Boolean get() = flags and FLAG_SYN != 0
        val fin: Boolean get() = flags and FLAG_FIN != 0
        val rst: Boolean get() = flags and FLAG_RST != 0
        val ack: Boolean get() = flags and FLAG_ACK != 0

        /** Window-scale shift from the SYN options, null when not offered. */
        fun windowScale(): Int? = windowScaleOf(options)

        companion object {
            /** Parses a Window Scale option out of raw TCP options bytes. */
            fun windowScaleOf(options: ByteArray): Int? {
                var i = 0
                while (i < options.size) {
                    when (options[i].toInt() and 0xFF) {
                        0 -> return null // EOL
                        1 -> i++ // NOP
                        3 -> // Window Scale, length 3
                            return if (i + 2 < options.size && (options[i + 1].toInt() and 0xFF) == 3) {
                                val v = options[i + 2].toInt() and 0xFF
                                if (v <= 14) v else null
                            } else {
                                null
                            }
                        else -> {
                            if (i + 1 >= options.size) return null
                            val len = options[i + 1].toInt() and 0xFF
                            if (len < 2) return null
                            i += len
                        }
                    }
                }
                return null
            }
        }
    }

    class Udp(
        val srcPort: Int,
        val dstPort: Int,
        val payloadOffset: Int,
        val payloadLength: Int
    )

    /**
     * Parses [length] bytes of [buf] as IPv4. Returns null for non-IPv4,
     * truncated, malformed, or fragmented packets — the relay drops those.
     */
    fun parse(buf: ByteArray, length: Int): Parsed? {
        if (length < HEADER_LEN) return null
        val vihl = buf[0].toInt() and 0xFF
        if (vihl ushr 4 != VERSION) return null
        val ihl = (vihl and 0x0F) * 4
        if (ihl < HEADER_LEN || ihl > length) return null
        val totalLen = u16(buf, 2)
        if (totalLen < ihl || totalLen > length) return null
        // Fragment offset != 0 → not the first fragment; we do not reassemble.
        if (u16(buf, 6) and 0x1FFF != 0) return null
        val protocol = buf[9].toInt() and 0xFF
        val src = ipv4String(buf, 12)
        val dst = ipv4String(buf, 16)
        return Parsed(src, dst, protocol, buf[8].toInt() and 0xFF, buf, ihl, totalLen - ihl)
    }

    fun tcp(p: Parsed): Tcp? {
        if (p.protocol != PROTO_TCP || p.payloadLength < TCP_HEADER_LEN) return null
        val o = p.payloadOffset
        val dataOff = ((p.buf[o + 12].toInt() and 0xF0) ushr 4) * 4
        if (dataOff < TCP_HEADER_LEN || dataOff > p.payloadLength) return null
        val options = if (dataOff > TCP_HEADER_LEN) {
            p.buf.copyOfRange(o + TCP_HEADER_LEN, o + dataOff)
        } else {
            ByteArray(0)
        }
        return Tcp(
            srcPort = u16(p.buf, o),
            dstPort = u16(p.buf, o + 2),
            seq = u32(p.buf, o + 4),
            ackNum = u32(p.buf, o + 8),
            flags = p.buf[o + 13].toInt() and 0x3F,
            window = u16(p.buf, o + 14),
            payloadOffset = o + dataOff,
            payloadLength = p.payloadLength - dataOff,
            options = options
        )
    }

    fun udp(p: Parsed): Udp? {
        if (p.protocol != PROTO_UDP || p.payloadLength < UDP_HEADER_LEN) return null
        val o = p.payloadOffset
        val udpLen = u16(p.buf, o + 4)
        if (udpLen < UDP_HEADER_LEN || udpLen > p.payloadLength) return null
        return Udp(
            srcPort = u16(p.buf, o),
            dstPort = u16(p.buf, o + 2),
            payloadOffset = o + UDP_HEADER_LEN,
            payloadLength = udpLen - UDP_HEADER_LEN
        )
    }

    /** Builds a complete IPv4+TCP packet. [options] must be a multiple of 4 bytes. */
    fun buildTcp(
        srcIp: String,
        dstIp: String,
        srcPort: Int,
        dstPort: Int,
        seq: Int,
        ackNum: Int,
        flags: Int,
        window: Int,
        payload: ByteArray? = null,
        payloadOff: Int = 0,
        payloadLen: Int = payload?.size ?: 0,
        options: ByteArray? = null
    ): ByteArray {
        val opts = options ?: ByteArray(0)
        require(opts.size % 4 == 0) { "TCP options must be 4-byte aligned: ${opts.size}" }
        val tcpHeaderLen = TCP_HEADER_LEN + opts.size
        val tcpLen = tcpHeaderLen + payloadLen
        val p = ByteArray(HEADER_LEN + tcpLen)
        writeIpv4Header(p, PROTO_TCP, srcIp, dstIp, tcpLen)
        val o = HEADER_LEN
        put16(p, o, srcPort)
        put16(p, o + 2, dstPort)
        put32(p, o + 4, seq)
        put32(p, o + 8, ackNum)
        p[o + 12] = ((tcpHeaderLen / 4) shl 4).toByte()
        p[o + 13] = (flags and 0x3F).toByte()
        put16(p, o + 14, window)
        // checksum at o+16 left zero for now
        if (opts.isNotEmpty()) System.arraycopy(opts, 0, p, o + TCP_HEADER_LEN, opts.size)
        if (payloadLen > 0 && payload != null) {
            System.arraycopy(payload, payloadOff, p, o + tcpHeaderLen, payloadLen)
        }
        val csum = transportChecksum(p, PROTO_TCP, srcIp, dstIp, o, tcpLen)
        put16(p, o + 16, csum)
        return p
    }

    /** Builds a complete IPv4+UDP packet. */
    fun buildUdp(
        srcIp: String,
        dstIp: String,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray,
        payloadOff: Int = 0,
        payloadLen: Int = payload.size
    ): ByteArray {
        val udpLen = UDP_HEADER_LEN + payloadLen
        val p = ByteArray(HEADER_LEN + udpLen)
        writeIpv4Header(p, PROTO_UDP, srcIp, dstIp, udpLen)
        val o = HEADER_LEN
        put16(p, o, srcPort)
        put16(p, o + 2, dstPort)
        put16(p, o + 4, udpLen)
        System.arraycopy(payload, payloadOff, p, o + UDP_HEADER_LEN, payloadLen)
        val csum = transportChecksum(p, PROTO_UDP, srcIp, dstIp, o, udpLen)
        // 0 means "no checksum" in UDP; an all-ones sum is transmitted as 0xFFFF.
        put16(p, o + 6, if (csum == 0) 0xFFFF else csum)
        return p
    }

    /** Builds a bare RST answering [flow]'s packet (no payload). */
    fun buildRst(
        srcIp: String,
        dstIp: String,
        srcPort: Int,
        dstPort: Int,
        seq: Int,
        ackNum: Int
    ): ByteArray = buildTcp(srcIp, dstIp, srcPort, dstPort, seq, ackNum, FLAG_RST or FLAG_ACK, 0)

    /** Internet checksum over [len] bytes starting at [off]. */
    fun checksum(buf: ByteArray, off: Int, len: Int, initial: Long = 0): Int {
        var sum = initial
        var i = off
        val end = off + len
        while (i + 1 < end) {
            sum += u16(buf, i).toLong()
            i += 2
        }
        if (i < end) sum += (buf[i].toInt() and 0xFF).toLong() shl 8
        while (sum ushr 16 != 0L) sum = (sum and 0xFFFF) + (sum ushr 16)
        return (sum.inv() and 0xFFFF).toInt()
    }

    fun ipv4Bytes(ip: String): ByteArray {
        val parts = ip.split(".")
        require(parts.size == 4) { "not an IPv4 literal: $ip" }
        return ByteArray(4) { i ->
            val v = parts[i].toIntOrNull() ?: throw IllegalArgumentException("not an IPv4 literal: $ip")
            require(v in 0..255) { "not an IPv4 literal: $ip" }
            v.toByte()
        }
    }

    fun ipv4String(buf: ByteArray, off: Int): String =
        "${buf[off].toInt() and 0xFF}.${buf[off + 1].toInt() and 0xFF}." +
            "${buf[off + 2].toInt() and 0xFF}.${buf[off + 3].toInt() and 0xFF}"

    internal fun u16(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)

    internal fun u32(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 24) or
            ((buf[off + 1].toInt() and 0xFF) shl 16) or
            ((buf[off + 2].toInt() and 0xFF) shl 8) or
            (buf[off + 3].toInt() and 0xFF)

    internal fun put16(buf: ByteArray, off: Int, v: Int) {
        buf[off] = ((v ushr 8) and 0xFF).toByte()
        buf[off + 1] = (v and 0xFF).toByte()
    }

    internal fun put32(buf: ByteArray, off: Int, v: Int) {
        buf[off] = ((v ushr 24) and 0xFF).toByte()
        buf[off + 1] = ((v ushr 16) and 0xFF).toByte()
        buf[off + 2] = ((v ushr 8) and 0xFF).toByte()
        buf[off + 3] = (v and 0xFF).toByte()
    }

    private fun writeIpv4Header(p: ByteArray, protocol: Int, srcIp: String, dstIp: String, payloadLen: Int) {
        val total = HEADER_LEN + payloadLen
        require(total <= 0xFFFF) { "packet too large: $total" }
        p[0] = ((VERSION shl 4) or (HEADER_LEN / 4)).toByte()
        p[1] = 0
        put16(p, 2, total)
        put16(p, 4, 0) // ID
        put16(p, 6, 0x4000) // DF, no fragment offset
        p[8] = 64 // TTL
        p[9] = protocol.toByte()
        put16(p, 10, 0) // header checksum placeholder
        System.arraycopy(ipv4Bytes(srcIp), 0, p, 12, 4)
        System.arraycopy(ipv4Bytes(dstIp), 0, p, 16, 4)
        put16(p, 10, checksum(p, 0, HEADER_LEN))
    }

    private fun transportChecksum(
        p: ByteArray,
        protocol: Int,
        srcIp: String,
        dstIp: String,
        off: Int,
        len: Int
    ): Int {
        // Pseudo-header: src words, dst words, zero+protocol word, length word.
        // Summed as 16-bit words — summing address *bytes* instead produces a
        // checksum the kernel rejects and every packet is silently dropped.
        var initial = 0L
        for (ip in listOf(srcIp, dstIp)) {
            val b = ipv4Bytes(ip)
            initial += ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
            initial += ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
        }
        initial += protocol.toLong()
        initial += len.toLong()
        return checksum(p, off, len, initial)
    }
}

/** Identifies one transport flow on the TUN side. */
data class FlowKey(
    val srcIp: String,
    val srcPort: Int,
    val dstIp: String,
    val dstPort: Int,
    val protocol: Int
)
