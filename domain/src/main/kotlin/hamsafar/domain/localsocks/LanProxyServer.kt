package hamsafar.domain.localsocks

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * LAN-sharing listener (v0.7.16): one port that answers both SOCKS5 and
 * HTTP-proxy clients. The protocol is chosen from the first byte the
 * client sends (0x05 → SOCKS5, anything else → HTTP), so a friend's
 * browser and a shell `curl --proxy` both work against the same port.
 *
 * Binds on every non-loopback IPv4 interface the app hands it (hotspot,
 * Wi-Fi) — never on loopback (the local SOCKS5 server owns that), so the
 * two listeners deliberately share one port number: LAN clients use
 * ``<phone-ip>:localProxyPort``, apps on the phone use
 * ``127.0.0.1:localProxyPort``. Only private (RFC1918/link-local/CGNAT)
 * sources are accepted; there is no switch to widen that.
 *
 * Security posture, none of it switchable off:
 *  - [ownAddresses] plus 127.0.0.0/8 are refused before any handshake;
 *  - optional username/password (SOCKS5 RFC 1929, HTTP Basic) with
 *    rate-limited failure logging;
 *  - per-connection idle timeout and a connection cap;
 *  - the relay buffers are bounded (one 8 KiB chunk per direction).
 *
 * Routing is delegated to [dial]; the app side stamps the pseudo-app
 * "LAN clients" on the flow so route rules can match it like any app.
 */
class LanProxyServer(
    private val port: Int,
    /** IPv4 addresses to bind; refreshed via [rebind] when the network changes. */
    private var bindAddresses: List<InetAddress>,
    /** The phone's own addresses (all interfaces + TUN): never accepted as clients. */
    private val ownAddresses: () -> Set<String>,
    private val allowList: LanAllowList,
    private val authUser: String?,
    private val authPassword: String?,
    private val maxConnections: Int,
    private val idleTimeoutMs: Int,
    private val dial: (host: String, port: Int, clientIp: String) -> Socket,
    private val log: (String) -> Unit = {},
    /**
     * Override for the built-in loopback/own-address refusal. Production
     * leaves it null (the hard-coded check runs); loopback tests inject
     * `{ null }`.
     */
    private val selfReason: ((String) -> String?)? = null
) {
    data class Client(
        val ip: String,
        val connectedAtMs: Long,
        val bytesUp: AtomicLong = AtomicLong(0),
        val bytesDown: AtomicLong = AtomicLong(0)
    )

    private val clients = ConcurrentHashMap<String, Client>()
    private val active = AtomicInteger(0)
    private val lastAuthFailureLogMs = AtomicLong(0)

    @Volatile
    private var servers: List<ServerSocket> = emptyList()

    @Volatile
    private var running = false

    private val acceptThreads = ArrayList<Thread>()

    /** Bound port (when constructed with port 0, the ephemeral port chosen). */
    @Volatile
    var boundPort: Int = port
        private set

    fun isRunning(): Boolean = running

    /** Snapshot for the settings screen; sorted by connect time. */
    fun clientsSnapshot(): List<Client> = clients.values.sortedBy { it.connectedAtMs }

    fun start() {
        if (running) return
        val bound = ArrayList<ServerSocket>()
        for (addr in bindAddresses) {
            val ss = ServerSocket()
            ss.reuseAddress = true
            try {
                ss.bind(InetSocketAddress(addr, port))
            } catch (e: Exception) {
                runCatching { ss.close() }
                log("lan-bind-fail addr=${addr.hostAddress}:$port err=${e.message}")
                continue
            }
            bound.add(ss)
            boundPort = ss.localPort
        }
        if (bound.isEmpty()) {
            log("lan-up port=$port servers=0 (no bindable interface)")
            return
        }
        // Publish the state BEFORE the accept threads exist. acceptLoop's
        // `while (running)` is evaluated the moment the thread is scheduled;
        // setting the flag afterwards let a fast thread see false, skip the
        // loop entirely and silently strand every connection in the backlog
        // (observed as rare 45 s hangs in CI, and the same ordering exists in
        // the LAN-sharing path on device).
        servers = bound
        running = true
        for (ss in bound) {
            val t = Thread({ acceptLoop(ss) }, "shahrah-lan-accept").apply {
                isDaemon = true
                start()
            }
            synchronized(acceptThreads) { acceptThreads.add(t) }
        }
        log("lan-up port=$boundPort servers=${bound.size} auth=${authActive()} max=$maxConnections")
    }

    /** Rebind after a Wi-Fi/hotspot switch. Cheap: closes old sockets. */
    fun rebind(newAddresses: List<InetAddress>) {
        if (!running) {
            bindAddresses = newAddresses
            return
        }
        val old = servers
        bindAddresses = newAddresses
        servers = emptyList()
        old.forEach { runCatching { it.close() } }
        start()
    }

    fun stop() {
        running = false
        servers.forEach { runCatching { it.close() } }
        servers = emptyList()
        synchronized(acceptThreads) {
            acceptThreads.forEach { it.interrupt() }
            acceptThreads.clear()
        }
        clients.clear()
    }

    private fun authActive(): Boolean =
        !authUser.isNullOrEmpty() && !authPassword.isNullOrEmpty()

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            val client = try {
                ss.accept()
            } catch (_: Exception) {
                break
            }
            Thread({ handle(client) }, "shahrah-lan-conn").apply {
                isDaemon = true
                start()
            }
        }
    }

    /** Returns a rejection reason, or null when the client may proceed. */
    internal fun rejectReason(clientIp: String): String? {
        // Never reachable from the phone itself: loopback is not bound, but
        // a client can still source from an own address on hotspot Wi-Fi.
        val self = if (selfReason != null) selfReason.invoke(clientIp) else builtinSelfReason(clientIp)
        if (self != null) return self
        if (!allowList.allows(clientIp)) return "not-allowed"
        return null
    }

    private fun builtinSelfReason(ip: String): String? {
        if (ip.startsWith("127.")) return "self"
        return if (ip in ownAddresses()) "self" else null
    }

    private fun handle(client: Socket) {
        val clientIp = client.inetAddress?.hostAddress ?: "?"
        val stat = Client(clientIp, System.currentTimeMillis())
        var admitted = false
        try {
            client.tcpNoDelay = true
            client.soTimeout = if (idleTimeoutMs > 0) idleTimeoutMs else 0

            // Connection cap first: a flood must not even get a handshake.
            // Increment, then compare: check-then-increment let two accepts
            // in flight both pass a full cap.
            val now = active.incrementAndGet()
            if (maxConnections > 0 && now > maxConnections) {
                active.decrementAndGet()
                log("lan-reject client=$clientIp reason=limit active=${now - 1}")
                return
            }
            val reason = rejectReason(clientIp)
            if (reason != null) {
                active.decrementAndGet()
                log("lan-reject client=$clientIp reason=$reason")
                return
            }

            admitted = true
            clients[clientIp + ":" + client.port] = stat
            log("lan-connect client=$clientIp")

            val ins = client.getInputStream()
            val outs = client.getOutputStream()
            val first = ins.read()
            if (first < 0) return
            if (first == 0x05) {
                handleSocks5(client, ins, outs, clientIp)
            } else {
                handleHttp(client, ins, outs, first, clientIp, stat)
            }
        } catch (_: SocketTimeoutException) {
            log("lan-idle-close client=$clientIp")
        } catch (_: Exception) {
            // Client vanished mid-handshake; nothing actionable.
        } finally {
            runCatching { client.close() }
            // Decrement only when this connection took a slot. Rejected
            // clients used to decrement too, driving `active` negative so
            // the cap stopped being enforced (and the first real client
            // could be counted out of existence).
            if (admitted) {
                clients.remove(clientIp + ":" + client.port)
                active.decrementAndGet()
            }
        }
    }

    // ---------------------------------------------------------------- SOCKS5

    private fun handleSocks5(client: Socket, ins: InputStream, outs: OutputStream, clientIp: String) {
        // Greeting already consumed its VER byte by the sniff.
        val nMethods = ins.read()
        if (nMethods <= 0) return
        val methods = ByteArray(nMethods)
        readFully(ins, methods)

        val wantAuth = authActive()
        val offered = methods.map { it.toInt() and 0xFF }
        val chosen = when {
            wantAuth && 0x02 in offered -> 0x02
            !wantAuth && 0x00 in offered -> 0x00
            else -> {
                outs.write(byteArrayOf(0x05, 0xFF.toByte()))
                outs.flush()
                logAuthFailure(clientIp, "socks greeting offered no acceptable method")
                return
            }
        }
        outs.write(byteArrayOf(0x05, chosen.toByte()))
        outs.flush()

        if (chosen == 0x02) {
            if (!socks5Auth(ins, outs, clientIp)) return
        }

        if (ins.read() != 0x05) return
        val cmd = ins.read()
        ins.read() // RSV
        val host = when (val atyp = ins.read()) {
            0x01 -> {
                val b = ByteArray(4); readFully(ins, b)
                InetAddress.getByAddress(b).hostAddress
            }
            0x03 -> {
                val len = ins.read()
                if (len <= 0) return
                val b = ByteArray(len); readFully(ins, b)
                String(b, Charsets.UTF_8)
            }
            0x04 -> {
                val b = ByteArray(16); readFully(ins, b)
                InetAddress.getByAddress(b).hostAddress
            }
            else -> {
                log("lan-socks client=$clientIp bad atyp $atyp")
                return
            }
        }
        val hi = ins.read(); val lo = ins.read()
        if (hi < 0 || lo < 0) return
        val dstPort = (hi shl 8) or lo

        if (cmd != 0x01) {
            reply(outs, 0x07)
            return
        }
        val upstream = try {
            dial(host, dstPort, clientIp)
        } catch (e: Exception) {
            log("lan-socks client=$clientIp dial $host:$dstPort failed: ${e.message}")
            reply(outs, 0x04)
            return
        }
        log("lan-socks client=$clientIp target=$host:$dstPort")
        reply(outs, 0x00)
        relay(client, upstream, clientIp)
    }

    private fun socks5Auth(ins: InputStream, outs: OutputStream, clientIp: String): Boolean {
        val ver = ins.read()
        if (ver != 0x01) return false
        val ulen = ins.read()
        if (ulen <= 0) return false
        val user = ByteArray(ulen); readFully(ins, user)
        val plen = ins.read()
        if (plen < 0) return false
        val pass = ByteArray(plen); readFully(ins, pass)
        val ok = constantTimeEquals(String(user, Charsets.UTF_8), authUser ?: "") &&
            constantTimeEquals(String(pass, Charsets.UTF_8), authPassword ?: "")
        outs.write(byteArrayOf(0x01, if (ok) 0 else 1))
        outs.flush()
        if (!ok) logAuthFailure(clientIp, "socks5 user/pass rejected user=${String(user, Charsets.UTF_8)}")
        return ok
    }

    // ------------------------------------------------------------------ HTTP

    private fun handleHttp(
        client: Socket, ins: InputStream, outs: OutputStream, firstByte: Int,
        clientIp: String, stat: Client
    ) {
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
        if (authActive()) {
            val creds = HttpProxyCodec.basicAuth(req.headers["proxy-authorization"])
            val ok = creds != null &&
                constantTimeEquals(creds.first, authUser ?: "") &&
                constantTimeEquals(creds.second, authPassword ?: "")
            if (!ok) {
                logAuthFailure(clientIp, "http basic rejected")
                outs.write(HttpProxyCodec.proxyAuthRequired())
                outs.flush()
                return
            }
        }

        val upstream = try {
            dial(req.host, req.port, clientIp)
        } catch (e: Exception) {
            log("lan-http client=$clientIp dial ${req.host}:${req.port} failed: ${e.message}")
            outs.write(HttpProxyCodec.badGateway())
            outs.flush()
            return
        }

        if (req.isConnect) {
            outs.write(HttpProxyCodec.connectEstablished())
            outs.flush()
            log("lan-http client=$clientIp connect ${req.host}:${req.port}")
            // Anything the client pipelined after the headers belongs to the tunnel.
            if (len > end) {
                upstream.getOutputStream().write(buf, end, len - end)
                upstream.getOutputStream().flush()
                stat.bytesUp.addAndGet((len - end).toLong())
            }
            relay(client, upstream, clientIp, stat)
        } else {
            log("lan-http client=$clientIp ${req.method} ${req.host}:${req.port}${req.path}")
            val uo = upstream.getOutputStream()
            uo.write(req.originRequest().toByteArray(Charsets.ISO_8859_1))
            // Body bytes already read past the headers.
            if (len > end) {
                uo.write(buf, end, len - end)
                stat.bytesUp.addAndGet((len - end).toLong())
            }
            uo.flush()
            relay(client, upstream, clientIp, stat)
        }
    }

    // ----------------------------------------------------------------- relay

    private fun relay(client: Socket, upstream: Socket, clientIp: String, stat: Client? = null) {
        val up = Thread({
            try {
                copyCounted(upstream.getInputStream(), client.getOutputStream(), stat?.bytesDown)
            } catch (_: Exception) {
            }
            runCatching { client.shutdownOutput() }
            runCatching { upstream.close() }
        }, "shahrah-lan-up").apply { isDaemon = true; start() }

        try {
            copyCounted(client.getInputStream(), upstream.getOutputStream(), stat?.bytesUp)
        } catch (_: Exception) {
        }
        runCatching { upstream.shutdownOutput() }
        up.join(1000)
        runCatching { upstream.close() }
        log("lan-close client=$clientIp")
    }

    /** Bounded-buffer copy; SO_TIMEOUT on the sockets provides idleness. */
    private fun copyCounted(ins: InputStream, outs: OutputStream, counter: AtomicLong?) {
        val buf = ByteArray(8192)
        while (true) {
            val r = ins.read(buf)
            if (r < 0) break
            outs.write(buf, 0, r)
            outs.flush()
            counter?.addAndGet(r.toLong())
        }
    }

    private fun reply(outs: OutputStream, rep: Int) {
        outs.write(byteArrayOf(0x05, rep.toByte(), 0, 0x01, 0, 0, 0, 0, 0, 0))
        outs.flush()
    }

    private fun logAuthFailure(clientIp: String, detail: String) {
        val now = System.currentTimeMillis()
        val last = lastAuthFailureLogMs.get()
        if (now - last >= 1000 && lastAuthFailureLogMs.compareAndSet(last, now)) {
            log("lan-auth-fail client=$clientIp $detail")
        }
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
        /** Pseudo-app package name LAN clients are routed as (v0.7.16). */
        const val LAN_CLIENTS_PACKAGE = "shahrah.lan.clients"

        private fun constantTimeEquals(a: String, b: String): Boolean {
            // java.security.MessageDigest.isEqual is also fine; length-safe
            // manual compare keeps this dependency-free.
            var diff = a.length xor b.length
            val n = maxOf(a.length, b.length)
            for (i in 0 until n) {
                val ca = if (i < a.length) a[i].code else 0
                val cb = if (i < b.length) b[i].code else 0
                diff = diff or (ca xor cb)
            }
            return diff == 0
        }
    }
}
