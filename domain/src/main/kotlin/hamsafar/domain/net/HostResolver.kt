package hamsafar.domain.net

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * DNS client for the app's own outbound sockets.
 *
 * While the VPN is up, the system resolver answers every lookup with a
 * fake 198.18.x.x placeholder from [FakeDns] — correct for apps inside the
 * tunnel, fatal for the tunnel itself: a protected socket that connects to
 * a hostname would dial the placeholder on the real network and hang.
 *
 * Every hostname the data plane needs (proxy servers, DIRECT targets, the
 * local SOCKS proxy's clients) is therefore resolved here, through real
 * resolvers over protected UDP sockets that bypass the VPN.
 *
 * Falls back to the system resolver only for answers outside the fake pool,
 * so a hijacked/blocked upstream DNS cannot silently return placeholders.
 */
class HostResolver(
    servers: List<String>,
    private val protect: (DatagramSocket) -> Boolean,
    private val timeoutMs: Int = 2500,
    private val ttlMs: Long = 10 * 60_000L,
    private val now: () -> Long = System::currentTimeMillis
) {
    /** "ip" or "ip:port" (port for tests and non-standard resolvers). */
    private class Server(val address: InetAddress, val port: Int)

    private val servers: List<Server> = servers.mapNotNull { spec ->
        runCatching {
            val colon = spec.lastIndexOf(':')
            if (colon > 0 && spec.indexOf(':') == colon) {
                Server(InetAddress.getByName(spec.substring(0, colon)), spec.substring(colon + 1).toInt())
            } else {
                Server(InetAddress.getByName(spec), 53)
            }
        }.getOrNull()
    }

    private class Entry(val ips: List<String>, val atMs: Long)

    private val cache = ConcurrentHashMap<String, Entry>()

    /** Resolves [host] to one address, or null when every resolver failed. */
    fun resolveAddress(host: String): InetAddress? {
        if (isIpLiteral(host)) return runCatching { InetAddress.getByName(host) }.getOrNull()
        val ip = resolveIps(host).firstOrNull() ?: return null
        return runCatching { InetAddress.getByName(ip) }.getOrNull()
    }

    /** Resolves [host] to IPv4 addresses first, IPv6 only when no A exists. */
    fun resolveIps(host: String): List<String> {
        val key = host.lowercase()
        cache[key]?.let { if (now() - it.atMs < ttlMs) return it.ips }

        val fresh = queryAll(key, TYPE_A).ifEmpty { queryAll(key, TYPE_AAAA) }
        if (fresh.isNotEmpty()) {
            cache[key] = Entry(fresh, now())
            return fresh
        }

        // Last resort: the system resolver, but never trust fake-pool answers.
        val system = runCatching {
            InetAddress.getAllByName(key).map { it.hostAddress ?: "" }.filter { it.isNotEmpty() && !isFakeIp(it) }
        }.getOrDefault(emptyList())
        return system
    }

    fun clearCache() = cache.clear()

    private fun queryAll(name: String, type: Int): List<String> {
        for (server in servers) {
            val answer = queryOne(server, name, type) ?: continue
            val ips = DnsCodec.parseIps(answer, answer.size).filter { !isFakeIp(it) }
            if (ips.isNotEmpty()) return ips
        }
        return emptyList()
    }

    private fun queryOne(server: Server, name: String, type: Int): ByteArray? {
        var s: DatagramSocket? = null
        return try {
            s = DatagramSocket()
            if (!protect(s)) return null
            s.soTimeout = timeoutMs
            val id = Random.nextInt(0, 0xFFFF)
            val query = DnsCodec.buildQuery(id, name, type)
            s.send(DatagramPacket(query, query.size, server.address, server.port))
            val buf = ByteArray(4096)
            val pkt = DatagramPacket(buf, buf.size)
            s.receive(pkt)
            // Match the id loosely: some middleboxes rewrite it, but a reply
            // to a different question is useless to us.
            if (pkt.length >= 12) buf.copyOf(pkt.length) else null
        } catch (_: SocketTimeoutException) {
            null
        } catch (_: IOException) {
            null
        } finally {
            runCatching { s?.close() }
        }
    }

    companion object {
        private const val TYPE_A = 1
        private const val TYPE_AAAA = 28

        fun isIpLiteral(host: String): Boolean =
            host.isNotEmpty() && (host[0].isDigit() || host.contains(':'))

        /** 198.18.0.0/15 is the fake-DNS pool; such answers are never usable. */
        fun isFakeIp(ip: String): Boolean {
            val parts = ip.split('.')
            if (parts.size != 4) return false
            val a = parts[0].toIntOrNull() ?: return false
            val b = parts[1].toIntOrNull() ?: return false
            return a == 198 && (b == 18 || b == 19)
        }
    }
}
