package hamsafar.app.net

import hamsafar.app.vpn.HamsafarVpnService
import hamsafar.domain.PingFailure
import hamsafar.domain.PingResult
import hamsafar.domain.PingSample
import hamsafar.domain.ProxyProfile
import hamsafar.domain.ProxyType
import hamsafar.domain.net.HttpConnect
import hamsafar.domain.net.ProxyDialException
import hamsafar.domain.net.Socks5
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Measures two independent things per proxy:
 *  - reachability: TCP connect to proxy host:port (3 rounds, median)
 *  - via proxy: SOCKS5/HTTP handshake + a tiny HTTP request through it,
 *    split into setup time and response time.
 *
 * Sockets are protected through the running tunnel, otherwise the request
 * itself would loop back into our own VPN.
 */
object PingClient {

    const val DEFAULT_TIMEOUT_MS = 5_000
    const val ROUNDS = 3

    /** Endpoint used for the through-proxy request; 204 keeps it tiny. */
    var targetHost: String = "connectivitycheck.gstatic.com"
    var targetPort: Int = 80
    var targetPath: String = "/generate_204"

    suspend fun ping(
        profile: ProxyProfile,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        rounds: Int = ROUNDS
    ): PingResult = withContext(Dispatchers.IO) {
        val samples = ArrayList<PingSample>(rounds)
        repeat(rounds) { samples += oneRound(profile, timeoutMs) }
        PingResult(samples = samples, testedAtEpochMs = System.currentTimeMillis())
    }

    private fun oneRound(profile: ProxyProfile, timeoutMs: Int): PingSample {
        val start = System.nanoTime()
        val socket = Socket()
        try {
            // protect() needs a bound fd; unbound sockets always fail it.
            socket.bind(InetSocketAddress(0))
            HamsafarVpnService.active?.protect(socket)
            socket.tcpNoDelay = true
            // While the VPN is up the system resolver hands out fake
            // 198.18.x.x placeholders; resolve through the same protected
            // resolver the tunnel uses. No live tunnel → plain lookup.
            val addr = HamsafarVpnService.active?.resolver?.resolveAddress(profile.host)
                ?: java.net.InetAddress.getByName(profile.host)
            socket.connect(InetSocketAddress(addr, profile.port), timeoutMs)
            val reachableMs = elapsedMs(start)

            val ins = BufferedInputStream(socket.getInputStream())
            val outs = BufferedOutputStream(socket.getOutputStream())
            socket.soTimeout = timeoutMs

            val setupStart = System.nanoTime()
            try {
                when (profile.type) {
                    ProxyType.SOCKS5 -> Socks5.handshake(ins, outs, profile, targetHost, targetPort)
                    ProxyType.HTTP -> HttpConnect.connect(ins, outs, profile, targetHost, targetPort)
                }
            } catch (e: ProxyDialException) {
                val msg = e.message.orEmpty()
                val reason = when {
                    msg.contains("auth", true) || msg.contains("401", true) ||
                        msg.contains("407", true) -> PingFailure.AUTH_FAILED
                    msg.contains("refused", true) -> PingFailure.REFUSED
                    else -> PingFailure.PROXY_ERROR
                }
                return PingSample(reachableMs = reachableMs, failure = reason)
            }
            val setupMs = elapsedMs(setupStart)

            val respStart = System.nanoTime()
            val request = "GET $targetPath HTTP/1.1\r\nHost: $targetHost\r\n" +
                "User-Agent: Hamsafar-Ping\r\nConnection: close\r\n\r\n"
            outs.write(request.toByteArray(Charsets.ISO_8859_1))
            outs.flush()
            val first = ins.read()
            val responseMs = elapsedMs(respStart)
            if (first < 0) {
                return PingSample(reachableMs = reachableMs, setupMs = setupMs, failure = PingFailure.HTTP_ERROR)
            }
            return PingSample(reachableMs = reachableMs, setupMs = setupMs, responseMs = responseMs)
        } catch (e: SocketTimeoutException) {
            return PingSample(failure = PingFailure.TIMEOUT)
        } catch (e: ConnectException) {
            val reason = if (e.message?.contains("refused", true) == true) PingFailure.REFUSED else PingFailure.UNREACHABLE
            return PingSample(failure = reason)
        } catch (e: NoRouteToHostException) {
            return PingSample(failure = PingFailure.UNREACHABLE)
        } catch (e: UnknownHostException) {
            return PingSample(failure = PingFailure.UNREACHABLE)
        } catch (e: IOException) {
            return PingSample(failure = PingFailure.PROXY_ERROR)
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun elapsedMs(sinceNanos: Long): Long = (System.nanoTime() - sinceNanos) / 1_000_000
}
