package hamsafar.domain.net

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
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
 * resolvers over protected sockets that bypass the VPN.
 *
 * Server order matters: the device's *current* network resolvers
 * ([dynamicServers]) come first — they are reachable by construction —
 * then the configured fallbacks, then DoH over hard-wired IPs. Hardcoded
 * public resolvers alone are not a plan: on filtered networks UDP/53 to
 * 8.8.8.8 or 1.1.1.1 is dropped and every dial would fail.
 *
 * A failed lookup is memoized briefly so a stalled server cannot make a
 * connection storm spend its whole budget retrying the same dead names.
 */
class HostResolver(
    servers: List<String>,
    private val protect: (DatagramSocket) -> Boolean,
    private val timeoutMs: Int = 2500,
    private val ttlMs: Long = 10 * 60_000L,
    private val now: () -> Long = System::currentTimeMillis,
    private val dynamicServers: () -> List<InetSocketAddress> = { emptyList() },
    private val dohEndpoints: List<String> = emptyList(),
    private val protectTcp: (Socket) -> Boolean = { true },
    private val systemResolve: (String) -> List<String> = { host ->
        runCatching {
            InetAddress.getAllByName(host)
                .map { it.hostAddress ?: "" }
                .filter { it.isNotEmpty() && !isFakeIp(it) }
        }.getOrDefault(emptyList())
    },
    private val log: (String) -> Unit = {}
) {
    /** "ip" or "ip:port" (port for tests and non-standard resolvers). */
    private class Server(val address: InetAddress, val port: Int)

    private val staticServers: List<Server> = servers.mapNotNull { spec -> parseServer(spec) }

    private class Entry(val ips: List<String>, val atMs: Long)

    private val cache = ConcurrentHashMap<String, Entry>()
    private val missing = ConcurrentHashMap<String, Long>()

    /**
     * Current servers to ask, in order: network-provided resolvers first,
     * then the statically configured fallbacks. Duplicates are dropped and
     * fake-pool addresses are refused (a resolver inside our own tunnel
     * would answer with placeholders forever).
     */
    private fun serverList(): List<Server> {
        val dynamic = runCatching { dynamicServers() }
            .getOrDefault(emptyList())
            .filter { it.port in 1..65535 && !isFakeIp(it.address.hostAddress ?: "") }
            .map { Server(it.address, it.port) }
        val all = dynamic + staticServers
        return all.distinctBy { (it.address.hostAddress ?: "") + "/" + it.port }.take(MAX_SERVERS)
    }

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
        missing[key]?.let { if (now() - it < MISS_TTL_MS) return emptyList() }

        val fresh = queryAll(key, TYPE_A)
            .ifEmpty { queryAll(key, TYPE_AAAA) }
            .ifEmpty { dohLookup(key) }
        if (fresh.isNotEmpty()) {
            cache[key] = Entry(fresh, now())
            missing.remove(key)
            return fresh
        }

        // Last resort: the system resolver, but never trust fake-pool answers.
        val system = systemResolve(key)
        if (system.isNotEmpty()) {
            cache[key] = Entry(system, now())
            return system
        }

        missing[key] = now()
        log("resolve failed: $key")
        return emptyList()
    }

    fun clearCache() {
        cache.clear()
        missing.clear()
    }

    private fun queryAll(name: String, type: Int): List<String> {
        for (server in serverList()) {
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

    // ------------------------------------------------------------------ DoH

    /** RFC 8484 fallback: HTTPS POST to resolvers reachable by raw IP. */
    private fun dohLookup(name: String): List<String> {
        for (endpoint in dohEndpoints) {
            for (type in intArrayOf(TYPE_A, TYPE_AAAA)) {
                val resp = queryDoh(endpoint, name, type) ?: continue
                val ips = DnsCodec.parseIps(resp, resp.size).filter { !isFakeIp(it) }
                if (ips.isNotEmpty()) return ips
            }
        }
        return emptyList()
    }

    private fun queryDoh(endpoint: String, name: String, type: Int): ByteArray? {
        var ssl: SSLSocket? = null
        return try {
            val uri = URI(endpoint)
            val host = uri.host ?: return null
            val port = if (uri.port > 0) uri.port else 443
            val path = (uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/") +
                (uri.rawQuery?.let { "?$it" } ?: "")

            val raw = Socket()
            if (!protectTcp(raw)) {
                runCatching { raw.close() }
                return null
            }
            raw.connect(InetSocketAddress(host, port), timeoutMs)
            raw.soTimeout = timeoutMs
            raw.tcpNoDelay = true
            val factory: SSLSocketFactory = SSLContext.getDefault().socketFactory
            ssl = factory.createSocket(raw, host, port, true) as SSLSocket
            ssl.startHandshake()

            val body = DnsCodec.buildQuery(0, name, type)
            val head = "POST $path HTTP/1.1\r\nHost: $host\r\n" +
                "Content-Type: application/dns-message\r\n" +
                "Accept: application/dns-message\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n"
            val out = ssl.outputStream
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            out.write(body)
            out.flush()

            val ins = BufferedInputStream(ssl.inputStream)
            val status = readLine(ins) ?: return null
            if (!status.contains(" 200")) return null
            var contentLength = -1
            while (true) {
                val line = readLine(ins) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0 && line.substring(0, colon).trim().equals("Content-Length", true)) {
                    contentLength = line.substring(colon + 1).trim().toIntOrNull() ?: -1
                }
            }
            val outBytes = ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            var total = 0
            while (total < MAX_DNS_BYTES) {
                val n = try {
                    ins.read(chunk)
                } catch (_: IOException) {
                    -1
                }
                if (n < 0) break
                outBytes.write(chunk, 0, n)
                total += n
                if (contentLength in 1..total) break
            }
            val data = outBytes.toByteArray()
            if (data.size >= 12) data else null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { ssl?.close() }
        }
    }

    /** Reads one CRLF-terminated header line; null on EOF/overflow. */
    private fun readLine(ins: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = try {
                ins.read()
            } catch (_: IOException) {
                return null
            }
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > 512) return null
        }
    }

    companion object {
        private const val TYPE_A = 1
        private const val TYPE_AAAA = 28

        /** Enough to survive a broken resolver, few enough to bound the wait. */
        private const val MAX_SERVERS = 4
        private const val MISS_TTL_MS = 20_000L
        private const val MAX_DNS_BYTES = 65_535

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

        private fun parseServer(spec: String): Server? = runCatching {
            val colon = spec.lastIndexOf(':')
            if (colon > 0 && spec.indexOf(':') == colon) {
                Server(InetAddress.getByName(spec.substring(0, colon)), spec.substring(colon + 1).toInt())
            } else {
                Server(InetAddress.getByName(spec), 53)
            }
        }.getOrNull()
    }
}
