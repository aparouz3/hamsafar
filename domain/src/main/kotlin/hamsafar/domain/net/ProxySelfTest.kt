package hamsafar.domain.net

import hamsafar.domain.ProxyProfile
import hamsafar.domain.ProxyType
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * End-to-end probe of one upstream proxy, run entirely outside the TUN.
 *
 * The diagnostic question it answers: "does this proxy, dialed the same way
 * Hamsafar dials it, actually reach the site?" If the self-test passes while
 * real traffic through the tunnel fails, the bug is in the TUN/relay path;
 * if it fails, the proxy (or its config) is the cause.
 *
 * [protect] must bind the socket to the underlying network (VpnService
 * `protect`), otherwise the probe's own traffic would re-enter the tunnel.
 * [resolve] supplies an IP literal for the "ip" mode run.
 */
object ProxySelfTest {

    enum class TargetMode { DOMAIN, IP }

    data class Step(val name: String, val ok: Boolean, val ms: Long, val detail: String = "")

    data class Result(
        val url: String,
        val mode: TargetMode,
        val ok: Boolean,
        val steps: List<Step>,
        val socksReply: Int = -1,
        val httpStatus: Int = -1,
        val err: String? = null
    ) {
        /** One-line verdict the user can act on. */
        fun verdict(): String = when {
            ok -> "proxy ok"
            steps.any { !it.ok && it.name == "tcp" } -> "proxy not reachable (port closed / refused / timeout)"
            steps.any { !it.ok && (it.name == "socks-auth" || it.name == "socks-connect" || it.name == "socks-reply") } ->
                "proxy refused the tunnel (auth or SOCKS reply)"
            steps.any { !it.ok && it.name == "tls" } -> "proxy cannot reach this site (TLS failed)"
            steps.any { !it.ok && it.name == "http" } -> "proxy reached the site but the request failed"
            else -> "failed before the site was reached"
        }

        fun asLogLine(profile: ProxyProfile): String {
            val stages = steps.joinToString(" ") { s ->
                "${s.name}=${if (s.ok) "ok(${s.ms}ms)" else "FAIL(${s.detail})"}"
            }
            val rep = if (socksReply >= 0) "0x%02x".format(socksReply) else "-"
            return "selftest ${profile.name} mode=${mode.name.lowercase()} ${profile.host}:${profile.port} " +
                "url=$url socksReply=$rep http=${if (httpStatus > 0) httpStatus else "-"} " +
                "$stages verdict=${verdict()}"
        }
    }

    private const val DEFAULT_TIMEOUT_MS = 7000

    fun run(
        profile: ProxyProfile,
        url: String,
        mode: TargetMode = TargetMode.DOMAIN,
        connectTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
        readTimeoutMs: Int = DEFAULT_TIMEOUT_MS * 2,
        resolve: (String) -> String? = { null },
        protect: (Socket) -> Boolean = { true }
    ): Result {
        val steps = ArrayList<Step>()
        var socksReply = -1
        var httpStatus = -1
        var sock: Socket? = null

        fun fail(name: String, ms: Long, e: Throwable): Result {
            steps += Step(name, false, ms, "${e.javaClass.simpleName}: ${e.message}")
            runCatching { sock?.close() }
            return Result(url, mode, false, steps, socksReply, httpStatus, e.message)
        }

        try {
            val uri = URI(url)
            val scheme = uri.scheme.lowercase()
            val host = uri.host ?: return Result(
                url, mode, false, listOf(Step("url", false, 0, "no host in $url")), err = "no host"
            )
            val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
            val path = (uri.rawPath?.ifEmpty { null } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")

            val connectHost = when (mode) {
                TargetMode.DOMAIN -> host
                TargetMode.IP -> resolve(host) ?: return Result(
                    url, mode, false, listOf(Step("dns", false, 0, "could not resolve $host")),
                    err = "dns failed"
                )
            }

            // 1. TCP to the proxy itself.
            var t0 = System.nanoTime()
            val s = Socket()
            sock = s
            if (!protect(s)) return fail("protect", 0, IllegalStateException("protect() refused the socket"))
            try {
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(profile.host, profile.port), connectTimeoutMs)
                s.soTimeout = readTimeoutMs
            } catch (e: Exception) {
                return fail("tcp", ms(t0), e)
            }
            steps += Step("tcp", true, ms(t0))

            // 2. Tunnel setup with the proxy (SOCKS5 or HTTP CONNECT).
            var stage = "socks-greeting"
            t0 = System.nanoTime()
            try {
                val input = s.getInputStream()
                val output = s.getOutputStream()
                val trace: (String, Int) -> Unit = { name, code ->
                    stage = name
                    if (name == "socks-reply") socksReply = code
                    if (name == "http-status") httpStatus = code
                }
                when (profile.type) {
                    ProxyType.SOCKS5 -> Socks5.handshake(input, output, profile, connectHost, port, trace)
                    ProxyType.HTTP -> HttpConnect.connect(input, output, profile, connectHost, port, trace)
                }
                steps += Step("socks-connect", true, ms(t0))
            } catch (e: Exception) {
                return fail(stage, ms(t0), e)
            }

            // 3. TLS to the site (SNI = the real domain even in IP mode).
            t0 = System.nanoTime()
            val tls: Socket
            try {
                val plain = sock!!
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val ssl = factory.createSocket(plain, host, port, true) as SSLSocket
                runCatching {
                    val params = ssl.sslParameters
                    params.endpointIdentificationAlgorithm = "HTTPS"
                    ssl.sslParameters = params
                }
                ssl.soTimeout = readTimeoutMs
                ssl.startHandshake()
                tls = ssl
                steps += Step("tls", true, ms(t0))
            } catch (e: Exception) {
                return fail("tls", ms(t0), e)
            }

            // 4. One small HTTPS request.
            t0 = System.nanoTime()
            try {
                val req = buildString {
                    append("GET ").append(path).append(" HTTP/1.1\r\n")
                    append("Host: ").append(host).append("\r\n")
                    append("User-Agent: Hamsafar-selftest\r\n")
                    append("Accept: */*\r\n")
                    append("Connection: close\r\n\r\n")
                }
                tls.getOutputStream().write(req.toByteArray(Charsets.ISO_8859_1))
                tls.getOutputStream().flush()
                val status = readStatusLine(tls.getInputStream())
                httpStatus = status ?: -1
                if (status == null) return fail("http", ms(t0), IllegalStateException("no status line"))
                steps += Step("http", true, ms(t0), "status $status")
            } catch (e: Exception) {
                return fail("http", ms(t0), e)
            }
            runCatching { tls.close() }
            return Result(url, mode, true, steps, socksReply, httpStatus)
        } catch (e: Exception) {
            return Result(url, mode, false, steps, socksReply, httpStatus, e.message)
        }
    }

    private fun ms(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000

    private fun readStatusLine(input: InputStream): Int? {
        val sb = StringBuilder()
        while (sb.length < 512) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        val parts = sb.toString().split(' ')
        if (parts.size < 2 || !parts[0].startsWith("HTTP/")) return null
        return parts[1].toIntOrNull()
    }
}
