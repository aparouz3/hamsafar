package hamsafar.domain.localsocks

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Local proxy listener bound to loopback that speaks both protocols on one
 * port:
 *  - SOCKS5 (RFC 1928, no auth, CONNECT only; BIND/UDP get "not
 *    supported"),
 *  - HTTP proxy (CONNECT tunnels and absolute-form requests rewritten to
 *    origin-form).
 *
 * Apps on the phone point at `127.0.0.1:[port]` (or `[::1]`) with either
 * scheme and get Hamsafar's own route table without the TUN path. The LAN
 * listener ([LanProxyServer]) accepts the same two protocols on the same
 * port number over non-loopback interfaces, so a single port number works
 * from the phone and from the network. The first byte decides the protocol
 * (`0x05` = SOCKS5). [dial] opens the upstream; throwing refuses the
 * connection.
 */
class Socks5Server(
    private val port: Int,
    private val dial: (host: String, port: Int) -> Socket,
    private val log: (String) -> Unit = {}
) {
    private val servers = ArrayList<ServerSocket>()
    private val acceptors = ArrayList<Thread>()

    @Volatile
    private var running = false

    /** Port actually bound (the requested one unless it was 0). */
    @Volatile
    var boundPort: Int = port
        private set

    fun isRunning(): Boolean = running

    fun start() {
        if (running) return
        val addrs = ArrayList<InetAddress>(2)
        addrs += InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        runCatching { InetAddress.getByName("::1") }.onSuccess { addrs += it }
        val bound = ArrayList<ServerSocket>(2)
        for (addr in addrs) {
            val ss = ServerSocket()
            ss.reuseAddress = true
            try {
                ss.bind(InetSocketAddress(addr, port))
            } catch (e: Exception) {
                runCatching { ss.close() }
                // ::1 may be missing on stripped kernels; IPv4 alone is fine.
                log("local-proxy: cannot bind [${addr.hostAddress}]:$port: ${e.message}")
                continue
            }
            bound += ss
            boundPort = ss.localPort
        }
        if (bound.isEmpty()) throw java.io.IOException("local proxy could not bind port $port")
        synchronized(servers) { servers += bound }
        running = true
        for (ss in bound) {
            val th = Thread({ acceptLoop(ss) }, "shahrah-local-accept").apply {
                isDaemon = true
                start()
            }
            synchronized(acceptors) { acceptors += th }
        }
        log("local-proxy listening on 127.0.0.1:$boundPort (SOCKS5 + HTTP)")
    }

    fun stop() {
        running = false
        synchronized(servers) {
            servers.forEach { runCatching { it.close() } }
            servers.clear()
        }
        synchronized(acceptors) {
            acceptors.forEach { it.interrupt() }
            acceptors.clear()
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            val client = try {
                ss.accept()
            } catch (_: Exception) {
                break
            }
            Thread({ handle(client) }, "shahrah-local-conn").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handle(client: Socket) {
        try {
            client.tcpNoDelay = true
            val ins = client.getInputStream()
            val outs = client.getOutputStream()
            val first = ins.read()
            if (first < 0) return
            if (first == VER) {
                handleSocks5(client, ins, outs)
            } else {
                handleHttp(client, ins, outs, first)
            }
        } catch (_: Exception) {
            // Client vanished mid-handshake; nothing to report.
        } finally {
            runCatching { client.close() }
        }
    }

    // ---------------------------------------------------------------- SOCKS5

    /** Greeting VER byte (0x05) already consumed by the protocol sniff. */
    private fun handleSocks5(client: Socket, ins: InputStream, outs: OutputStream) {
        val nMethods = ins.read()
        if (nMethods <= 0) return
        val methods = ByteArray(nMethods)
        readFully(ins, methods)
        if (methods.none { (it.toInt() and 0xFF) == AUTH_NONE }) {
            outs.write(byteArrayOf(VER.toByte(), AUTH_NONE_UNACCEPTABLE.toByte()))
            outs.flush()
            return
        }
        outs.write(byteArrayOf(VER.toByte(), AUTH_NONE.toByte()))
        outs.flush()

        // Request: VER, CMD, RSV, ATYP, ADDR, PORT.
        if (ins.read() != VER) return
        val cmd = ins.read()
        ins.read() // RSV
        val host = when (val atyp = ins.read()) {
            ATYP_IPV4 -> {
                val b = ByteArray(4)
                readFully(ins, b)
                InetAddress.getByAddress(b).hostAddress
            }
            ATYP_DOMAIN -> {
                val len = ins.read()
                if (len <= 0) return
                val b = ByteArray(len)
                readFully(ins, b)
                String(b, Charsets.UTF_8)
            }
            ATYP_IPV6 -> {
                val b = ByteArray(16)
                readFully(ins, b)
                InetAddress.getByAddress(b).hostAddress
            }
            else -> {
                log("socks5: bad ATYP $atyp")
                return
            }
        }
        val hi = ins.read()
        val lo = ins.read()
        if (hi < 0 || lo < 0) return
        val dstPort = (hi shl 8) or lo

        if (cmd != CMD_CONNECT) {
            reply(outs, REP_COMMAND_UNSUPPORTED)
            return
        }

        val upstream = try {
            dial(host, dstPort)
        } catch (e: Exception) {
            log("socks5: dial $host:$dstPort failed: ${e.message}")
            reply(outs, REP_HOST_UNREACHABLE)
            return
        }
        reply(outs, REP_SUCCESS)
        relay(client, upstream)
    }

    // ------------------------------------------------------------------ HTTP

    private fun handleHttp(client: Socket, ins: InputStream, outs: OutputStream, firstByte: Int) {
        val buf = ByteArray(HttpProxyCodec.MAX_HEADER_BYTES)
        buf[0] = firstByte.toByte()
        var len = 1
        var end = -1
        while (true) {
            when (val scan = HttpProxyCodec.scanHeaderEnd(buf, len)) {
                is HttpProxyCodec.Scan.Complete -> {
                    end = scan.end
                    break
                }
                HttpProxyCodec.Scan.TooBig -> {
                    outs.write(HttpProxyCodec.badRequest())
                    outs.flush()
                    return
                }
                HttpProxyCodec.Scan.NeedMore -> {
                    val r = ins.read(buf, len, buf.size - len)
                    if (r < 0) return
                    len += r
                }
            }
        }
        val headerText = String(buf, 0, end, Charsets.ISO_8859_1)
        val req = HttpProxyCodec.parse(headerText)
        if (req == null) {
            outs.write(HttpProxyCodec.badRequest())
            outs.flush()
            return
        }

        val upstream = try {
            dial(req.host, req.port)
        } catch (e: Exception) {
            log("http: dial ${req.host}:${req.port} failed: ${e.message}")
            outs.write(HttpProxyCodec.badGateway())
            outs.flush()
            return
        }

        if (req.isConnect) {
            outs.write(HttpProxyCodec.connectEstablished())
            outs.flush()
            // Anything the client pipelined after the headers belongs to the tunnel.
            if (len > end) {
                upstream.getOutputStream().write(buf, end, len - end)
                upstream.getOutputStream().flush()
            }
        } else {
            val uo = upstream.getOutputStream()
            uo.write(req.originRequest().toByteArray(Charsets.ISO_8859_1))
            if (len > end) {
                uo.write(buf, end, len - end)
            }
            uo.flush()
        }
        relay(client, upstream)
    }

    // ----------------------------------------------------------------- relay

    private fun relay(client: Socket, upstream: Socket) {
        val pump = Thread({
            runCatching { upstream.getInputStream().copyTo(client.getOutputStream()) }
            runCatching { client.shutdownOutput() }
            runCatching { upstream.close() }
        }, "shahrah-local-up").apply {
            isDaemon = true
            start()
        }
        runCatching { client.getInputStream().copyTo(upstream.getOutputStream()) }
        runCatching { upstream.shutdownOutput() }
        pump.join(1000)
        runCatching { upstream.close() }
    }

    private fun reply(outs: OutputStream, rep: Int) {
        // BND.ADDR is a don't-care 0.0.0.0:0.
        outs.write(byteArrayOf(VER.toByte(), rep.toByte(), 0, ATYP_IPV4.toByte(), 0, 0, 0, 0, 0, 0))
        outs.flush()
    }

    private fun readFully(ins: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val r = ins.read(buf, off, buf.size - off)
            if (r < 0) throw java.io.EOFException()
            off += r
        }
    }

    companion object {
        const val DEFAULT_PORT = 10800

        private const val VER = 0x05
        private const val AUTH_NONE = 0x00
        private const val AUTH_NONE_UNACCEPTABLE = 0xFF
        private const val CMD_CONNECT = 0x01
        private const val ATYP_IPV4 = 0x01
        private const val ATYP_DOMAIN = 0x03
        private const val ATYP_IPV6 = 0x04
        private const val REP_SUCCESS = 0x00
        private const val REP_HOST_UNREACHABLE = 0x04
        private const val REP_COMMAND_UNSUPPORTED = 0x07
    }
}
