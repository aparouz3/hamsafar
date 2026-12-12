package hamsafar.domain.localsocks

import java.util.Base64

/**
 * Bounded HTTP proxy request parsing for the LAN listener (v0.7.16).
 *
 * Pure functions, heavily unit-tested: the raw header block is capped by
 * the caller, and every malformed shape returns null instead of throwing.
 * Supports the two forms a browser/app sends a proxy:
 *  - CONNECT host:port HTTP/1.1            (HTTPS tunnels)
 *  - METHOD http://host[:port]/path HTTP/1.1 (plain HTTP absolute-form)
 *  - METHOD /path HTTP/1.1 + Host header   (origin-form; host from header)
 */
object HttpProxyCodec {

    data class Request(
        val method: String,
        val host: String,
        val port: Int,
        /** Origin-form path for plain HTTP, or null for CONNECT tunnels. */
        val path: String?,
        /** Header block (name → value); header names lower-cased. */
        val headers: Map<String, String>,
        val isConnect: Boolean
    ) {
        /** Rebuilt request line + headers for a plain-HTTP upstream. */
        fun originRequest(): String {
            val sb = StringBuilder()
            sb.append(method).append(' ').append(path ?: "/").append(" HTTP/1.1\r\n")
            for ((name, value) in headers) {
                // Hop-by-hop and auth headers are for us, not the origin.
                if (name == "proxy-connection" || name == "proxy-authorization") continue
                if (name == "connection") continue
                sb.append(name.replaceFirstChar { c -> c.uppercase() })
                    .append(": ").append(value).append("\r\n")
            }
            if ("host" !in headers) {
                val h = if (port == 80) host else "$host:$port"
                sb.append("Host: $h\r\n")
            }
            sb.append("\r\n")
            return sb.toString()
        }
    }

    /** Result of scanning a raw header block for the terminating blank line. */
    sealed class Scan {
        /** `bytes` = bytes consumed so far, header end index at `end` (exclusive, incl. CRLFCRLF). */
        data class Complete(val end: Int) : Scan()
        object NeedMore : Scan()
        object TooBig : Scan()
    }

    fun scanHeaderEnd(buf: ByteArray, len: Int): Scan {
        for (i in 0 until len - 3) {
            if (buf[i] == '\r'.code.toByte() && buf[i + 1] == '\n'.code.toByte() &&
                buf[i + 2] == '\r'.code.toByte() && buf[i + 3] == '\n'.code.toByte()
            ) {
                return Scan.Complete(i + 4)
            }
        }
        // Tolerate bare-LF endings from sloppy clients.
        for (i in 0 until len - 1) {
            if (buf[i] == '\n'.code.toByte() && buf[i + 1] == '\n'.code.toByte()) {
                return Scan.Complete(i + 2)
            }
        }
        return if (len >= MAX_HEADER_BYTES) Scan.TooBig else Scan.NeedMore
    }

    fun parse(headerBlock: String): Request? {
        val lines = headerBlock.replace("\r\n", "\n").split('\n')
        if (lines.isEmpty()) return null
        val parts = lines[0].trim().split(' ').filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        if (method.any { !it.isLetter() }) return null
        val target = parts[1]

        val headers = LinkedHashMap<String, String>()
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val name = line.substring(0, idx).trim().lowercase()
            val value = line.substring(idx + 1).trim()
            if (name.isNotEmpty()) headers[name] = value
        }

        if (method == "CONNECT") {
            val hp = parseHostPort(target) ?: return null
            return Request(method, hp.first, hp.second, null, headers, isConnect = true)
        }

        // Plain HTTP, absolute-form or origin-form.
        if (target.startsWith("http://", ignoreCase = true)) {
            val rest = target.substring(7)
            val slash = rest.indexOf('/')
            val authority = if (slash >= 0) rest.substring(0, slash) else rest
            val path = if (slash >= 0) rest.substring(slash) else "/"
            val hp = parseHostPort(authority, defaultPort = 80) ?: return null
            return Request(method, hp.first, hp.second, path.ifEmpty { "/" }, headers, isConnect = false)
        }
        if (target.startsWith("/")) {
            val hostHeader = headers["host"] ?: return null
            val hp = parseHostPort(hostHeader, defaultPort = 80) ?: return null
            return Request(method, hp.first, hp.second, target, headers, isConnect = false)
        }
        return null
    }

    /** `host`, `host:port`, `[ipv6]`, `[ipv6]:port`. */
    fun parseHostPort(value: String, defaultPort: Int = 443): Pair<String, Int>? {
        val v = value.trim()
        if (v.isEmpty()) return null
        if (v.startsWith("[")) {
            val close = v.indexOf(']')
            if (close < 0) return null
            val host = v.substring(1, close)
            val rest = v.substring(close + 1)
            if (rest.isEmpty()) return host to defaultPort
            if (!rest.startsWith(":")) return null
            val port = rest.substring(1).toIntOrNull() ?: return null
            return if (port in 1..65535) host to port else null
        }
        val colon = v.lastIndexOf(':')
        if (colon < 0) {
            return if (v.any { it == '/' || it == ' ' }) null else v to defaultPort
        }
        val port = v.substring(colon + 1).toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        val host = v.substring(0, colon)
        return if (host.isEmpty() || host.any { it == '/' || it == ' ' }) null else host to port
    }

    /** Decodes `Proxy-Authorization: Basic …`; constant-time compare in caller. */
    fun basicAuth(headerValue: String?): Pair<String, String>? {
        val v = headerValue?.trim() ?: return null
        if (!v.startsWith("Basic ", ignoreCase = true)) return null
        val decoded = runCatching {
            String(Base64.getDecoder().decode(v.substring(6).trim()), Charsets.UTF_8)
        }.getOrNull() ?: return null
        val idx = decoded.indexOf(':')
        if (idx < 0) return null
        return decoded.substring(0, idx) to decoded.substring(idx + 1)
    }

    fun connectEstablished(): ByteArray =
        "HTTP/1.1 200 Connection Established\r\nProxy-Connection: keep-alive\r\n\r\n"
            .toByteArray(Charsets.US_ASCII)

    fun proxyAuthRequired(realm: String = "Shahrah"): ByteArray =
        ("HTTP/1.1 407 Proxy Authentication Required\r\n" +
            "Proxy-Authenticate: Basic realm=\"$realm\"\r\n" +
            "Content-Length: 0\r\nConnection: close\r\n\r\n")
            .toByteArray(Charsets.US_ASCII)

    fun badRequest(): ByteArray =
        "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            .toByteArray(Charsets.US_ASCII)

    fun badGateway(): ByteArray =
        "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            .toByteArray(Charsets.US_ASCII)

    const val MAX_HEADER_BYTES = 16 * 1024
}
