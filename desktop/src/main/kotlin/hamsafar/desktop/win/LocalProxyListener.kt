package hamsafar.desktop.win

import hamsafar.domain.RouteDecision
import hamsafar.engine.RoutingSnapshot
import hamsafar.engine.TunnelEngine
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * The loopback listener for system-proxy mode (and a phone sharing point in
 * TUN mode). One port speaks both SOCKS5 and HTTP CONNECT/plain proxy, so
 * WinINet needs a single `127.0.0.1:<port>` server string. Protocol is sniffed
 * from the first byte, like the LAN listener on Android.
 *
 * Routing goes through the shared engine's `openUpstream`, so the exact same
 * TunnelRouter rules apply; the local process is stamped as the client app
 * (`exe:<name>`) so process rules match here too — the same lookup the TUN
 * path uses.
 */
class LocalProxyListener(
    private val port: Int,
    private val engine: TunnelEngine?,
    private val snapshotProvider: () -> RoutingSnapshot,
    private val ownerResolver: WindowsFlowOwnerResolver,
    private val log: (String) -> Unit = {}
) {
    @Volatile private var running = false
    @Volatile private var server: ServerSocket? = null
    private var acceptor: Thread? = null

    fun start() {
        if (running) return
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), port))
        server = ss
        running = true
        acceptor = Thread({ acceptLoop(ss) }, "shahrah-proxy-accept").apply {
            isDaemon = true
            start()
        }
        log("proxy-listen 127.0.0.1:$port")
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
        acceptor?.interrupt()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            val client = runCatching { ss.accept() }.getOrElse { break }
            Thread({ handle(client) }, "shahrah-proxy-conn").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handle(client: Socket) {
        try {
            client.tcpNoDelay = true
            client.soTimeout = 30_000
            val ins = client.getInputStream()
            val outs = client.getOutputStream()
            val first = ins.read()
            if (first < 0) return
            val clientPort = client.port
            val owner = ownerResolver.resolve(
                hamsafar.domain.FlowInfo.Protocol.TCP, "127.0.0.1", clientPort, "127.0.0.1", 0
            )
            val appId = owner.appId ?: "exe:unknown.exe"
            if (first == 0x05) {
                handleSocks5(client, ins, outs, appId)
            } else {
                handleHttp(client, ins, outs, first, appId)
            }
        } catch (e: Exception) {
            log("proxy-conn err=${e.javaClass.simpleName}:${e.message}")
        } finally {
            runCatching { client.close() }
        }
    }

    private fun dial(host: String, port: Int, appId: String): Socket {
        val eng = engine ?: throw IllegalStateException("engine not started")
        return eng.openUpstream(host, port, appId)
    }

    private fun decisionLabel(d: RouteDecision): String = when (d) {
        is RouteDecision.Proxy -> "proxy=${d.profileId}"
        RouteDecision.Direct -> "direct"
        RouteDecision.Block -> "block"
    }

    private fun explain(appId: String, host: String, port: Int): String {
        val snap = snapshotProvider()
        val flow = hamsafar.domain.FlowInfo(
            protocol = hamsafar.domain.FlowInfo.Protocol.TCP,
            srcIp = "127.0.0.1", dstIp = "", srcPort = 0, dstPort = port,
            uid = -1, packageName = appId, domain = host.lowercase()
        )
        return decisionLabel(snap.route(flow))
    }

    private fun handleSocks5(client: Socket, ins: java.io.InputStream, outs: java.io.OutputStream, appId: String) {
        val nMethods = ins.read()
        if (nMethods <= 0) return
        val methods = ByteArray(nMethods)
        readFully(ins, methods)
        val offered = methods.map { it.toInt() and 0xFF }
        if (0x00 !in offered) {
            outs.write(byteArrayOf(0x05, 0xFF.toByte()))
            outs.flush()
            return
        }
        outs.write(byteArrayOf(0x05, 0x00))
        outs.flush()
        if (ins.read() != 0x05) return
        val cmd = ins.read()
        val rsv = ins.read()
        val atyp = ins.read()
        if (cmd != 0x01 || rsv != 0) {
            replySocks5(outs, 0x07)
            return
        }
        val host: String = when (atyp) {
            0x01 -> {
                val b = ByteArray(4); readFully(ins, b)
                b.joinToString(".") { (it.toInt() and 0xFF).toString() }
            }
            0x03 -> {
                val len = ins.read()
                val b = ByteArray(len); readFully(ins, b)
                String(b, Charsets.UTF_8)
            }
            0x04 -> {
                val b = ByteArray(16); readFully(ins, b)
                InetAddress.getByAddress(b).hostAddress ?: ""
            }
            else -> {
                replySocks5(outs, 0x08)
                return
            }
        }
        val hi = ins.read(); val lo = ins.read()
        val port = ((hi and 0xFF) shl 8) or (lo and 0xFF)
        log("proxy-socks5 app=$appId target=$host:$port route=${explain(appId, host, port)}")
        val upstream = try {
            dial(host, port, appId)
        } catch (e: Exception) {
            replySocks5(outs, 0x05)
            log("proxy-dial-fail app=$appId target=$host:$port err=${e.message}")
            return
        }
        replySocks5(outs, 0x00)
        relay(client, upstream)
    }

    private fun handleHttp(
        client: Socket, ins: java.io.InputStream, outs: java.io.OutputStream,
        first: Int, appId: String
    ) {
        val buf = ByteArray(8192)
        var total = 1
        var complete = false
        loop@ while (total < buf.size - 1) {
            val n = ins.read()
            if (n < 0) break@loop
            buf[total++] = n.toByte()
            if (n == 0x0A) {
                val s = String(buf, 0, total, Charsets.ISO_8859_1)
                if (s.endsWith("\r\n\r\n") || s == "\n") { complete = true; break@loop }
            }
        }
        val text = String(buf, 0, total, Charsets.ISO_8859_1)
        val lines = text.split("\r\n", "\n")
        val requestLine = lines.firstOrNull().orEmpty()
        val parts = requestLine.split(" ")
        if (parts.size < 2) {
            writeHttp(outs, 400, "Bad Request")
            return
        }
        val method = parts[0].uppercase()
        val target = parts[1]
        val hostPort: Pair<String, Int>? = when (method) {
            "CONNECT" -> parseHostPort(target, 443)
            else -> parseAbsoluteForm(target)
        }
        if (hostPort == null) {
            writeHttp(outs, 400, "Bad Request")
            return
        }
        val (host, port) = hostPort
        log("proxy-http app=$appId target=$host:$port route=${explain(appId, host, port)}")
        val upstream = try {
            dial(host, port, appId)
        } catch (e: Exception) {
            writeHttp(outs, 502, "Bad Gateway")
            log("proxy-dial-fail app=$appId target=$host:$port err=${e.message}")
            return
        }
        if (method == "CONNECT") {
            outs.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            outs.flush()
        } else {
            // Plain-proxy absolute-form: forward the request line (plus the
            // headers already read) as-is to the origin.
            upstream.getOutputStream().write(buf, 0, total)
            upstream.getOutputStream().flush()
        }
        relay(client, upstream)
    }

    private fun parseHostPort(s: String, defaultPort: Int): Pair<String, Int>? {
        val trimmed = s.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("[")) {
            val end = trimmed.indexOf(']')
            if (end < 0) return null
            val host = trimmed.substring(1, end)
            val rest = trimmed.substring(end + 1)
            val port = if (rest.startsWith(":")) rest.substring(1).toIntOrNull() ?: return null else defaultPort
            return host to port
        }
        val idx = trimmed.lastIndexOf(':')
        if (idx < 0) return trimmed to defaultPort
        val host = trimmed.substring(0, idx)
        val port = trimmed.substring(idx + 1).toIntOrNull() ?: return null
        if (host.isBlank() || port !in 1..65535) return null
        return host to port
    }

    private fun parseAbsoluteForm(target: String): Pair<String, Int>? {
        val schemeEnd = target.indexOf("://")
        if (schemeEnd < 0) return null
        val scheme = target.substring(0, schemeEnd).lowercase()
        val defaultPort = if (scheme == "https") 443 else 80
        var authority = target.substring(schemeEnd + 3)
        val slash = authority.indexOf('/')
        if (slash >= 0) authority = authority.substring(0, slash)
        val at = authority.lastIndexOf('@')
        if (at >= 0) authority = authority.substring(at + 1)
        return parseHostPort(authority, defaultPort)
    }

    private fun replySocks5(outs: java.io.OutputStream, rep: Int) {
        outs.write(
            byteArrayOf(
                0x05, rep.toByte(), 0x00, 0x01,
                0, 0, 0, 0, 0, 0
            )
        )
        outs.flush()
    }

    private fun writeHttp(outs: java.io.OutputStream, code: Int, reason: String) {
        val body = reason.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code $reason\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        outs.write(head.toByteArray(Charsets.ISO_8859_1))
        outs.write(body)
        outs.flush()
    }

    private fun relay(a: Socket, b: Socket) {
        val t1 = Thread({ copy(a, b) }, "shahrah-proxy-relay").apply { isDaemon = true }
        val t2 = Thread({ copy(b, a) }, "shahrah-proxy-relay").apply { isDaemon = true }
        t1.start(); t2.start()
        t1.join(); t2.join()
        runCatching { a.close() }
        runCatching { b.close() }
    }

    private fun copy(from: Socket, to: Socket) {
        try {
            val input = from.getInputStream()
            val output = to.getOutputStream()
            val buf = ByteArray(16384)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                output.write(buf, 0, n)
                output.flush()
            }
        } catch (_: Exception) {
        } finally {
            runCatching { to.shutdownOutput() }
        }
    }

    private fun readFully(ins: java.io.InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = ins.read(buf, off, buf.size - off)
            if (n < 0) throw java.io.EOFException("short read")
            off += n
        }
    }
}
