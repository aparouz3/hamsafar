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
        /** [ech] means the ClientHello carried the ECH extension: the outer
         *  SNI is a front name and must not be trusted for routing. */
        data class Found(val name: String, val ech: Boolean = false) : Result
        object Incomplete : Result
        object NotTls : Result
    }

    private const val RECORD_HANDSHAKE = 0x16
    private const val HANDSHAKE_CLIENT_HELLO = 0x01
    private const val EXT_SERVER_NAME = 0x0000
    private const val EXT_ENCRYPTED_CLIENT_HELLO = 0xFE0D

    fun parse(buf: ByteArray, len: Int): Result {
        if (len < 1) return Result.Incomplete
        if (buf[0].toInt() and 0xFF != RECORD_HANDSHAKE) return Result.NotTls
        if (len < 6) return Result.Incomplete
        if (buf[5].toInt() and 0xFF != HANDSHAKE_CLIENT_HELLO) return Result.NotTls

        var pos = 9
        // client_version(2) + random(32)
        pos += 34
        if (pos >= len) return Result.Incomplete
        pos += 1 + (buf[pos].toInt() and 0xFF) // session id
        if (pos + 2 > len) return Result.Incomplete
        pos += 2 + u16(buf, pos) // cipher suites
        if (pos >= len) return Result.Incomplete
        pos += 1 + (buf[pos].toInt() and 0xFF) // compression methods
        if (pos == len) return Result.NotTls // no extensions: no SNI
        if (pos + 2 > len) return Result.Incomplete
        val extTotal = u16(buf, pos)
        pos += 2
        val extEnd = pos + extTotal
        if (extEnd > len) return Result.Incomplete

        var name: String? = null
        var ech = false
        while (pos + 4 <= extEnd) {
            val type = u16(buf, pos)
            val extLen = u16(buf, pos + 2)
            pos += 4
            if (pos + extLen > extEnd) return Result.NotTls
            when (type) {
                EXT_SERVER_NAME -> if (name == null) name = sniName(buf, pos, extLen)
                // Encrypted ClientHello: the visible SNI is a front name, not
                // the site the client wants. Callers must not route by it.
                EXT_ENCRYPTED_CLIENT_HELLO -> ech = true
            }
            pos += extLen
        }
        val found = name
        return if (found.isNullOrEmpty()) Result.NotTls else Result.Found(found, ech)
    }

    private fun sniName(buf: ByteArray, start: Int, extLen: Int): String? {
        if (extLen < 5) return null
        var p = start + 2 // skip server_name_list length
        val listEnd = start + extLen
        while (p + 3 <= listEnd) {
            val nameType = buf[p].toInt() and 0xFF
            val nameLen = u16(buf, p + 1)
            p += 3
            if (p + nameLen > listEnd) return null
            if (nameType == 0 && nameLen > 0) {
                return String(buf, p, nameLen, Charsets.US_ASCII).lowercase()
            }
            p += nameLen
        }
        return null
    }

    private fun u16(b: ByteArray, o: Int): Int = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
}
