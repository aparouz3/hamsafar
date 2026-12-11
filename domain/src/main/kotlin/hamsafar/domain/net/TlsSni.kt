package hamsafar.domain.net

/**
 * Extracts the SNI server name from the start of a TLS ClientHello.
 *
 * Used when DNS is poisoned: an app connects to a sinkhole IP, we stop
 * answering with RST, read the first bytes instead, learn the real host
 * from the ClientHello and dial that host through the route table.
 *
 * Deliberately tolerant of partial input: a ClientHello often arrives
 * split over several TCP segments, so the caller retries with the
 * accumulated buffer until [Incomplete] turns into [Found] or [NotTls].
 */
object TlsSni {

    sealed interface Result {
        data class Found(val name: String) : Result
        object Incomplete : Result
        object NotTls : Result
    }

    private const val RECORD_HANDSHAKE = 0x16
    private const val HANDSHAKE_CLIENT_HELLO = 0x01
    private const val EXT_SERVER_NAME = 0x0000

    fun parse(buf: ByteArray, len: Int): Result {
        if (len < 1) return Result.Incomplete
        if (buf[0].toInt() and 0xFF != RECORD_HANDSHAKE) return Result.NotTls
        if (len < 6) return Result.Incomplete
        if (buf[5].toInt() and 0xFF != HANDSHAKE_CLIENT_HELLO) return Result.NotTls
        // Handshake body length: three bytes at 6..8 (we only need a bound).
        val hsLen = ((buf[6].toInt() and 0xFF) shl 16) or
            ((buf[7].toInt() and 0xFF) shl 8) or
            (buf[8].toInt() and 0xFF)
        val recordEnd = 9 + hsLen
        if (recordEnd > buf.size && recordEnd > len) return Result.Incomplete

        var pos = 9
        // client_version(2) + random(32)
        pos += 34
        if (pos >= len) return Result.Incomplete
        pos += 1 + (buf[pos].toInt() and 0xFF) // session id
        if (pos + 2 > len) return Result.Incomplete
        pos += 2 + u16(buf, pos) // cipher suites
        if (pos >= len) return Result.Incomplete
        pos += 1 + (buf[pos].toInt() and 0xFF) // compression methods
        if (pos == len) return Result.Incomplete // no extensions: nothing to find
        if (pos + 2 > len) return Result.Incomplete
        val extEnd = pos + 2 + u16(buf, pos)
        pos += 2
        val limit = minOf(extEnd, len)
        while (pos + 4 <= limit) {
            val type = u16(buf, pos)
            val extLen = u16(buf, pos + 2)
            pos += 4
            if (pos + extLen > limit) {
                return if (extEnd > len) Result.Incomplete else Result.NotTls
            }
            if (type == EXT_SERVER_NAME) {
                if (extLen < 5) return Result.NotTls
                var p = pos + 2 // list length
                val listEnd = pos + extLen
                while (p + 3 <= listEnd) {
                    val nameType = buf[p].toInt() and 0xFF
                    val nameLen = u16(buf, p + 1)
                    p += 3
                    if (p + nameLen > listEnd) return Result.NotTls
                    if (nameType == 0 && nameLen > 0) {
                        val name = String(buf, p, nameLen, Charsets.US_ASCII).lowercase()
                        return if (name.isEmpty()) Result.NotTls else Result.Found(name)
                    }
                    p += nameLen
                }
                return Result.NotTls
            }
            pos += extLen
        }
        return if (extEnd > len) Result.Incomplete else Result.NotTls
    }

    private fun u16(b: ByteArray, o: Int): Int = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
}
