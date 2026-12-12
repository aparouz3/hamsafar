package hamsafar.domain.net

/**
 * Extracts the `Host:` header from the start of a plain HTTP/1.x request.
 *
 * Port-80 flows carry no TLS ClientHello, so this is the only way to learn
 * the destination name when the flow arrived with a raw IP (cached DNS,
 * DoH, hardcoded address).
 */
object HttpHost {

    sealed interface Result {
        data class Found(val host: String) : Result
        object Incomplete : Result
        object NotHttp : Result
    }

    private val METHODS = listOf(
        "GET ", "POST ", "HEAD ", "PUT ", "DELETE ", "OPTIONS ",
        "PATCH ", "TRACE ", "CONNECT "
    )
    const val MAX_HEADER_BYTES = 8192

    /**
     * Parses the buffered request head. Returns [Result.Incomplete] while no
     * line terminator has arrived yet so the caller can keep buffering.
     */
    fun parse(buf: ByteArray, len: Int): Result {
        if (len == 0) return Result.Incomplete
        if (len < 4) {
            return if (looksLikePrefix(buf, len)) Result.Incomplete else Result.NotHttp
        }
        if (!looksLikePrefix(buf, len)) return Result.NotHttp
        val text = String(buf, 0, len, Charsets.ISO_8859_1)
        // Header block either ended, or we already have a full first line and
        // can still look for Host before the rest arrives.
        val firstLineEnd = text.indexOf("\r\n").let { if (it < 0) text.indexOf('\n') else it }
        if (firstLineEnd < 0) {
            return if (len >= MAX_HEADER_BYTES) Result.NotHttp else Result.Incomplete
        }
        val head = text.substring(0, firstLineEnd + 1)
        if (head.startsWith("CONNECT ")) return Result.NotHttp
        val hostLine = text.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("Host:", ignoreCase = true) }
            ?: return if (text.contains("\r\n\r\n") || text.contains("\n\n")) {
                Result.NotHttp
            } else if (len >= MAX_HEADER_BYTES) {
                Result.NotHttp
            } else {
                Result.Incomplete
            }
        val host = hostLine.substring(5).trim().substringBefore(':').trim().lowercase()
        return if (host.isEmpty()) Result.NotHttp else Result.Found(host)
    }

    private fun looksLikePrefix(buf: ByteArray, len: Int): Boolean {
        val head = String(buf, 0, minOf(len, 8), Charsets.ISO_8859_1)
        return METHODS.any { m ->
            if (head.length <= m.length) m.startsWith(head) else m == head.substring(0, m.length)
        } || (head.length > 8 && METHODS.any { head.startsWith(it) })
    }
}
