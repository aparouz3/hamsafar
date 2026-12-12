package hamsafar.domain.net

import hamsafar.domain.ProxyProfile
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64

/**
 * Minimal HTTP CONNECT tunnel client (RFC 7231 §4.3.6).
 *
 * Sends one CONNECT, reads the status line and headers, and leaves the
 * streams positioned at the tunnel payload. Proxy auth uses Basic.
 */
object HttpConnect {

    private const val MAX_HEADER_BYTES = 8192

    fun connect(
        input: InputStream,
        output: OutputStream,
        proxy: ProxyProfile,
        host: String,
        port: Int,
        trace: ((stage: String, code: Int) -> Unit)? = null
    ) {
        trace?.invoke("http-connect", -1)
        val authority = if (host.contains(':') && !host.startsWith("[")) "[$host]:$port" else "$host:$port"
        val sb = StringBuilder()
        sb.append("CONNECT ").append(authority).append(" HTTP/1.1\r\n")
        sb.append("Host: ").append(authority).append("\r\n")
        if (!proxy.username.isNullOrEmpty()) {
            val token = Base64.getEncoder()
                .encodeToString("${proxy.username}:${proxy.password.orEmpty()}".toByteArray(Charsets.UTF_8))
            sb.append("Proxy-Authorization: Basic ").append(token).append("\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        output.flush()

        val statusLine = readLine(input)
        val parts = statusLine.split(' ')
        if (parts.size < 2 || !parts[0].startsWith("HTTP/")) {
            throw ProxyDialException("http proxy: bad status line: $statusLine")
        }
        val code = parts[1].toIntOrNull()
            ?: throw ProxyDialException("http proxy: bad status line: $statusLine")
        trace?.invoke("http-status", code)
        if (code == 407) throw ProxyDialException("http proxy: authentication required (407)")
        if (code !in 200..299) throw ProxyDialException("http proxy: CONNECT rejected with $code")

        // Drain headers until the empty line.
        var total = statusLine.length + 2
        while (true) {
            val line = readLine(input)
            total += line.length + 2
            if (total > MAX_HEADER_BYTES) throw ProxyDialException("http proxy: response headers too large")
            if (line.isEmpty()) break
        }
    }

    private fun readLine(input: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) throw ProxyDialException("http proxy: unexpected EOF in response")
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                return sb.toString()
            }
            sb.append(b.toChar())
            if (sb.length > MAX_HEADER_BYTES) throw ProxyDialException("http proxy: response line too long")
        }
    }
}
