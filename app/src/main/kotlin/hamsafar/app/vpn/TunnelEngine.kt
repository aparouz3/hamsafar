package hamsafar.app.vpn

import hamsafar.domain.DnsMode
import hamsafar.domain.FakeDns
import hamsafar.domain.FlowInfo
import hamsafar.domain.ProxyProfile
import hamsafar.domain.ProxyType
import hamsafar.domain.RouteDecision
import hamsafar.domain.net.DnsCodec
import hamsafar.domain.net.FlowKey
import hamsafar.domain.net.HostResolver
import hamsafar.domain.net.HttpConnect
import hamsafar.domain.net.IpPacket
import hamsafar.domain.net.ProxyDialException
import hamsafar.domain.net.Socks5
import hamsafar.domain.net.TcpRelay
import hamsafar.domain.net.TlsSni
import java.io.Closeable
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * The data plane: reads IPv4 packets off the TUN fd, terminates TCP in
 * userspace with [TcpRelay], relays UDP with per-flow datagram sockets,
 * answers DNS locally in fake-IP mode, and routes every flow through the
 * current [RoutingSnapshot] to DIRECT / a SOCKS5 or HTTP proxy / BLOCK.
 *
 * Threading: one reader thread (TUN → dispatch), one writer thread
 * (queue → TUN), one dialer pool, one reader thread per live TCP flow,
 * one reader thread per live UDP flow, and one housekeeping thread.
 * All per-flow state is confined to the flow's lock.
 */
class TunnelEngine(
    private val tunIn: FileInputStream,
    private val tunOut: FileOutputStream,
    private val fakeDns: FakeDns,
    private val uidLookup: (FlowInfo.Protocol, srcIp: String, srcPort: Int, dstIp: String, dstPort: Int) -> Int,
    private val packageLookup: (Int) -> String?,
    private val protectSocket: (Socket) -> Boolean,
    private val protectDatagram: (DatagramSocket) -> Boolean,
    private val fakeDnsAddress: String,
    private val upstreamDns: List<String>,
    private val resolver: HostResolver,
    private val log: (String) -> Unit = {}
) {
    companion object {
        const val MTU = 1500
        private const val MAX_PENDING_BYTES = 16384
        private const val MAX_READ = 32767
        private const val WRITE_QUEUE = 512
        private const val DNS_TTL_SEC = 3600
        private const val UDP_IDLE_MS = 120_000L
        private const val HOUSEKEEPING_MS = 1_000L
        private const val DIAL_TIMEOUT_MS = 15_000
    }

    private val running = AtomicBoolean(false)
    private var v6DropCount = 0
    private val writeQueue = LinkedBlockingQueue<ByteArray>(WRITE_QUEUE)
    private val tcpFlows = ConcurrentHashMap<FlowKey, TcpFlow>()
    private val udpFlows = ConcurrentHashMap<FlowKey, UdpFlow>()
    // Dialing blocks on DNS resolution and the proxy handshake, so the pool
    // must absorb a browser's connection burst; 8 threads left SYNs queued
    // behind slow lookups and looked like "nothing connects".
    private val dialers: ExecutorService = Executors.newFixedThreadPool(24)
    private val flowCountRef = AtomicInteger(0)
    private var reader: Thread? = null
    private var writer: Thread? = null
    private var housekeeper: Thread? = null

    @Volatile
    private var snapshot: RoutingSnapshot = RoutingSnapshot.empty()

    fun updateSnapshot(next: RoutingSnapshot) {
        snapshot = next
    }

    /**
     * Opens one upstream connection for a host:port pair outside the TUN
     * path — used by the local SOCKS5 server so other apps can borrow this
     * route table. Applies the same route matching (domain rules included),
     * proxy handshakes and protected sockets as tunnelled flows.
     *
     * Throws [ProxyDialException] when the route blocks the flow or no
     * upstream can be reached.
     */
    fun openUpstream(host: String, port: Int): Socket {
        require(port in 1..65535) { "port out of range: $port" }
        val literal = HostResolver.isIpLiteral(host)
        val flow = FlowInfo(
            protocol = FlowInfo.Protocol.TCP,
            srcIp = "127.0.0.1",
            dstIp = if (literal) host else "",
            srcPort = 0,
            dstPort = port,
            uid = -1,
            packageName = null,
            domain = if (literal) null else host.lowercase()
        )
        val snap = snapshot
        val decision = snap.route(flow)
        try {
            when (decision) {
                RouteDecision.Block -> throw ProxyDialException("blocked by route")
                is RouteDecision.Proxy -> {
                    val chain = proxyChain(snap, decision)
                    if (chain.isEmpty()) {
                        throw ProxyDialException("proxy ${decision.profileId} missing/disabled")
                    }
                    var last: Exception? = null
                    for (profile in chain) {
                        try {
                            return openViaProxy(profile, host, port)
                        } catch (e: Exception) {
                            last = e
                        }
                    }
                    throw ProxyDialException("all proxies failed: ${last?.message}")
                }
                RouteDecision.Direct -> return openDirect(host, port)
            }
        } catch (e: Exception) {
            throw if (e is ProxyDialException) e else ProxyDialException(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Primary proxy plus the route's fallback proxy, de-duplicated. */
    private fun proxyChain(snap: RoutingSnapshot, decision: RouteDecision.Proxy): List<ProxyProfile> {
        val primary = snap.proxy(decision.profileId)
        val fallback = decision.fallbackProfileId
            ?.let { snap.proxy(it) }
            ?.takeIf { it.id != primary?.id }
        return listOfNotNull(primary, fallback)
    }

    /**
     * A fresh socket ready for protect(). VpnService.protect() only works on
     * a socket that already has an fd; an unbound `Socket()` has none, so the
     * call returns false on every Android version. Binding to the wildcard
     * address first gives it one.
     */
    private fun newDialSocket(): Socket {
        val s = Socket()
        s.bind(InetSocketAddress(0))
        return s
    }

    /**
     * ISP DNS-poison sinkholes (10.10.34.x on Iranian networks) have no route
     * and only waste the 15 s connect timeout per flow. RST immediately so
     * apps retry against the fake-DNS answers instead of hanging. Traffic to
     * this range is never legitimate.
     */
    private fun isSinkholeAddress(ip: String): Boolean = ip.startsWith("10.10.34.")

    /** Connects to [profile] and completes the SOCKS5/HTTP handshake. */
    private fun openViaProxy(
        profile: ProxyProfile,
        targetHost: String,
        targetPort: Int
    ): Socket {
        var s: Socket? = null
        try {
            s = newDialSocket()
            if (!protectSocket(s)) throw ProxyDialException("protect() failed for proxy socket")
            val addr = resolver.resolveAddress(profile.host)
                ?: throw ProxyDialException("cannot resolve proxy host ${profile.host}")
            s.connect(InetSocketAddress(addr, profile.port), DIAL_TIMEOUT_MS)
            s.soTimeout = DIAL_TIMEOUT_MS
            val ins = s.getInputStream()
            val outs = s.getOutputStream()
            when (profile.type) {
                ProxyType.SOCKS5 -> Socks5.handshake(ins, outs, profile, targetHost, targetPort)
                ProxyType.HTTP -> HttpConnect.connect(ins, outs, profile, targetHost, targetPort)
            }
            s.soTimeout = 0
            return s
        } catch (e: Exception) {
            closeQuietly(s)
            throw e
        }
    }

    /** Protected direct socket to [host]:[port]. */
    private fun openDirect(host: String, port: Int): Socket {
        var s: Socket? = null
        try {
            s = newDialSocket()
            if (!protectSocket(s)) throw IOException("protect() failed for direct socket")
            val addr = resolver.resolveAddress(host)
                ?: throw ProxyDialException("cannot resolve $host")
            s.connect(InetSocketAddress(addr, port), DIAL_TIMEOUT_MS)
            s.soTimeout = 0
            return s
        } catch (e: Exception) {
            closeQuietly(s)
            throw e
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        writer = thread(name = "hamsafar-tun-write") { writeLoop() }
        housekeeper = thread(name = "hamsafar-housekeeping") { housekeepingLoop() }
        reader = thread(name = "hamsafar-tun-read") { readLoop() }
    }

    /** Stops all threads and closes every live flow. Safe to call twice. */
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        reader?.interrupt()
        writer?.interrupt()
        housekeeper?.interrupt()
        for (flow in tcpFlows.values) flow.close()
        for (flow in udpFlows.values) flow.close()
        tcpFlows.clear()
        udpFlows.clear()
        dialers.shutdownNow()
        try {
            tunIn.close()
        } catch (_: IOException) {
        }
        try {
            tunOut.close()
        } catch (_: IOException) {
        }
        flowCountRef.set(0)
    }

    // ------------------------------------------------------------------ TUN

    private fun readLoop() {
        val buf = ByteArray(MAX_READ)
        try {
            while (running.get()) {
                val n = tunIn.read(buf)
                if (n <= 0) {
                    if (n < 0) break else continue
                }
                dispatch(buf, n)
            }
        } catch (_: IOException) {
            // fd closed under us during stop(); normal shutdown path
        } catch (t: Throwable) {
            log("tun read loop died: ${t.message}")
        }
    }

    private fun dispatch(buf: ByteArray, length: Int) {
        // Diagnostic: non-IPv4 never reaches the log otherwise. If a device
        // sends v6 DNS/QUIC into the TUN, this stays invisible unless counted.
        if (length > 0 && (buf[0].toInt() ushr 4) == 6) {
            v6DropCount++
            if (v6DropCount <= 5 || v6DropCount % 100 == 0) {
                log("drop IPv6 packet (#$v6DropCount)")
            }
            return
        }
        val p = IpPacket.parse(buf, length) ?: return
        when (p.protocol) {
            IpPacket.PROTO_TCP -> dispatchTcp(buf, p)
            IpPacket.PROTO_UDP -> dispatchUdp(buf, p)
            else -> Unit // ICMP and friends: dropped
        }
    }

    private fun dispatchTcp(buf: ByteArray, p: IpPacket.Parsed) {
        val seg = IpPacket.tcp(p) ?: return
        val key = FlowKey(p.srcIp, seg.srcPort, p.dstIp, seg.dstPort, IpPacket.PROTO_TCP)

        val existing = tcpFlows[key]
        if (existing != null) {
            existing.feed(buf, seg)
            return
        }

        if (!seg.syn) {
            // No session for a non-SYN segment: tell the client it is gone.
            writeTun(
                IpPacket.buildRst(
                    srcIp = key.dstIp, dstIp = key.srcIp,
                    srcPort = key.dstPort, dstPort = key.srcPort,
                    seq = seg.ackNum, ackNum = seg.seq + seg.payloadLength + (if (seg.fin) 1 else 0)
                )
            )
            return
        }

        val flow = TcpFlow(key, seg.seq)
        if (tcpFlows.putIfAbsent(key, flow) == null) {
            flow.start()
        }
    }

    private fun dispatchUdp(buf: ByteArray, p: IpPacket.Parsed) {
        val dg = IpPacket.udp(p) ?: return
        val payload = buf.copyOfRange(dg.payloadOffset, dg.payloadOffset + dg.payloadLength)

        if (dg.dstPort == 53) {
            // Any plaintext DNS inside the tunnel goes through the fake
            // resolver. Apps that resolve through the underlying network's
            // DNS (192.168.x.1, pre-configured 8.8.8.8, stuck resolver state)
            // would otherwise get filtered answers — on Iranian ISPs
            // blocked domains resolve to the 10.10.34.x sinkhole — and then
            // hang dialing dead IPs.
            log("dns-in ${p.srcIp}:${dg.srcPort} -> ${p.dstIp}:53")
            answerDns(p, dg, payload, buf)
            return
        }

        val key = FlowKey(p.srcIp, dg.srcPort, p.dstIp, dg.dstPort, IpPacket.PROTO_UDP)
        val existing = udpFlows[key]
        if (existing != null) {
            existing.send(payload)
            return
        }

        val flow = UdpFlow(key)
        if (udpFlows.putIfAbsent(key, flow) == null) {
            flow.start(payload)
        }
    }

    private fun writeTun(packet: ByteArray) {
        if (!writeQueue.offer(packet)) {
            // Queue full: drop the newest packet, the stack retransmits.
            log("write queue full, dropping packet")
        }
    }

    private fun writeLoop() {
        try {
            while (running.get()) {
                val packet = writeQueue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                tunOut.write(packet)
                tunOut.flush()
            }
        } catch (_: IOException) {
            // tun fd closed during stop()
        } catch (_: InterruptedException) {
            // stop() was called
        } catch (t: Throwable) {
            log("tun write loop died: ${t.message}")
        }
    }

    // ------------------------------------------------------------- routing

    private fun flowInfo(key: FlowKey, protocol: FlowInfo.Protocol): FlowInfo {
        val uid = uidLookup(protocol, key.srcIp, key.srcPort, key.dstIp, key.dstPort)
        val pkg = if (uid >= 0) packageLookup(uid) else null
        val domain = fakeDns.reverseLookup(key.dstIp)
        return FlowInfo(
            protocol = protocol,
            srcIp = key.srcIp,
            dstIp = key.dstIp,
            srcPort = key.srcPort,
            dstPort = key.dstPort,
            uid = uid,
            packageName = pkg,
            domain = domain
        )
    }

    private fun hostFor(key: FlowKey): String = fakeDns.reverseLookup(key.dstIp) ?: key.dstIp

    // ------------------------------------------------------------------ TCP

    private inner class TcpFlow(val key: FlowKey, private val synSeq: Int) : TcpRelay.Sink {
        private val lock = Any()
        private var relay: TcpRelay? = null
        private var socket: Socket? = null
        private val dead = AtomicBoolean(false)
        private var sentBytes = 0L
        private var recvBytes = 0L

        /** Bytes the client sent before the upstream dial finished. */
        private var pending: java.io.ByteArrayOutputStream? = null
        private var pendingDialStarted = false

        fun start() {
            bumpFlows(1)
            try {
                dialers.execute { dial() }
            } catch (e: Exception) {
                log("dial rejected: ${e.message}")
                sendRstToClient()
                finishQuietly()
            }
        }

        fun feed(buf: ByteArray, seg: IpPacket.Tcp) {
            synchronized(lock) {
                relay?.onSegment(buf, seg)
            }
        }

        private fun dial() {
            if (!running.get()) {
                finishQuietly()
                return
            }
            val flow = flowInfo(key, FlowInfo.Protocol.TCP)
            val explained = snapshot.explain(flow)
            log(
                "decide ${flow.dstIp}:${flow.dstPort}" +
                    (flow.domain?.let { " ($it)" } ?: "") +
                    " -> ${explained.decision}" +
                    (explained.routeId?.let { " route=$it" } ?: "") +
                    (if (explained.globalExclusion) " global-exclusion" else "") +
                    (if (flow.uid >= 0) " uid=${flow.packageName ?: flow.uid}" else " uid=?")
            )
            if (isSinkholeAddress(key.dstIp)) {
                if (key.dstPort == 443 || key.dstPort == 8443) {
                    // DNS for this host was poisoned (ISP intercept). Do not RST:
                    // read the TLS ClientHello and dial the SNI host instead.
                    log("sinkhole SNI wait ${flow.dstIp}:${flow.dstPort} uid=${flow.uid}")
                    startPendingSni()
                } else {
                    log("drop suspect sinkhole flow ${flow.dstIp}:${flow.dstPort} uid=${flow.uid}")
                    sendRstToClient()
                    finishQuietly()
                }
                return
            }
            if (key.dstIp == fakeDnsAddress && key.dstPort != 53) {
                log("drop non-dns traffic to fake dns ${flow.dstIp}:${flow.dstPort} uid=${flow.uid}")
                sendRstToClient()
                finishQuietly()
                return
            }
            when (val decision = explained.decision) {
                RouteDecision.Block -> {
                    log("block TCP ${flow.dstIp}:${flow.dstPort} uid=${flow.uid}")
                    sendRstToClient()
                    finishQuietly()
                }

                is RouteDecision.Proxy -> {
                    val chain = proxyChain(snapshot, decision)
                    if (chain.isEmpty()) {
                        // A deleted/disabled profile must not kill the flow:
                        // fall back to the default action instead of an RST.
                        if (snapshot.settings.killSwitch) {
                            log("proxy ${decision.profileId} missing/disabled, killing TCP flow (kill switch)")
                            sendRstToClient()
                            finishQuietly()
                        } else {
                            log("proxy ${decision.profileId} missing/disabled, falling back to direct")
                            dialDirect(flow)
                        }
                    } else {
                        dialProxy(chain, flow)
                    }
                }
                RouteDecision.Direct -> dialDirect(flow)
            }
        }

        /** Tries [chain] in order; the fallback proxy covers a dead primary. */
        private fun dialProxy(chain: List<ProxyProfile>, flow: FlowInfo, target: String = hostFor(key)) {
            var last: Exception? = null
            for ((index, profile) in chain.withIndex()) {
                var s: Socket? = null
                try {
                    s = openViaProxy(profile, target, key.dstPort)
                    attachSocket(s, "proxy ${profile.name} ${flow.dstIp}:${flow.dstPort}")
                    if (index > 0) {
                        log("fallback proxy ${profile.name} connected ${flow.dstIp}:${flow.dstPort}")
                    }
                    return
                } catch (e: Exception) {
                    closeQuietly(s)
                    last = e
                    log("proxy dial failed (${profile.name}) ${flow.dstIp}:${flow.dstPort}: ${e.message}")
                }
            }
            log("all proxies failed ${flow.dstIp}:${flow.dstPort}: ${last?.message}")
            if (snapshot.settings.killSwitch) {
                sendRstToClient()
                finishQuietly()
            } else {
                log("falling back to direct ${flow.dstIp}:${flow.dstPort}")
                dialDirect(flow)
            }
        }

        private fun dialDirect(flow: FlowInfo, target: String = hostFor(key)) {
            var s: Socket? = null
            try {
                s = newDialSocket()
                if (!protectSocket(s)) throw IOException("protect() failed for direct socket")
                // In fake-DNS mode the client dialed a 198.18.x.x placeholder;
                // the socket must connect to the real name, not the placeholder.
                // The system resolver is fake while this VPN owns the network,
                // so names go through the protected resolver, never getByName.
                val directAddr = resolver.resolveAddress(target)
                    ?: throw ProxyDialException("cannot resolve $target")
                s.connect(InetSocketAddress(directAddr, key.dstPort), DIAL_TIMEOUT_MS)
                s.soTimeout = 0
                attachSocket(s, "direct ${flow.dstIp}:${flow.dstPort}")
            } catch (e: Exception) {
                closeQuietly(s)
                log("direct dial failed ${flow.dstIp}:${flow.dstPort}: ${e.message}")
                sendRstToClient()
                finishQuietly()
            }
        }

        /**
         * Sinkhole path: answer the SYN now and relay nothing upstream yet.
         * The client's first bytes are the TLS ClientHello; once the SNI is
         * known we dial the real host through the normal route table.
         */
        private fun startPendingSni() {
            synchronized(lock) {
                if (dead.get()) return
                pending = java.io.ByteArrayOutputStream(8192)
                relay = TcpRelay(
                    flow = key,
                    clientIsn = synSeq,
                    mtu = MTU,
                    sink = this,
                    emit = { packet -> writeTun(packet) }
                )
            }
        }

        /** Called under [lock] for every client byte while no socket exists. */
        private fun maybeDialPending() {
            if (pendingDialStarted) return
            val p = pending ?: return
            val buf = p.toByteArray()
            when (val r = TlsSni.parse(buf, buf.size)) {
                is TlsSni.Result.Found -> {
                    pendingDialStarted = true
                    log("sni ${r.name} from ${key.dstIp}:${key.dstPort} client:${key.srcPort}")
                    try {
                        dialers.execute { dialPendingHost(r.name) }
                    } catch (e: Exception) {
                        log("dial rejected: ${e.message}")
                        sendRstToClient()
                        finishQuietly()
                    }
                }

                TlsSni.Result.Incomplete -> Unit

                TlsSni.Result.NotTls -> {
                    log("sinkhole flow not TLS ${key.dstIp}:${key.dstPort} client:${key.srcPort}")
                    sendRstToClient()
                    finishQuietly()
                }
            }
        }

        /** Dials the host recovered from the ClientHello, then flushes pending bytes. */
        private fun dialPendingHost(host: String) {
            if (dead.get()) return
            val flow = flowInfo(key, FlowInfo.Protocol.TCP).copy(domain = host)
            val explained = snapshot.explain(flow)
            log(
                "decide host $host ${flow.dstIp}:${flow.dstPort} -> ${explained.decision}" +
                    (explained.routeId?.let { " route=$it" } ?: "")
            )
            when (val d = explained.decision) {
                RouteDecision.Block -> {
                    log("block host $host")
                    sendRstToClient()
                    finishQuietly()
                }

                is RouteDecision.Proxy -> {
                    val chain = proxyChain(snapshot, d)
                    if (chain.isEmpty()) dialDirect(flow, host) else dialProxy(chain, flow, host)
                }

                RouteDecision.Direct -> dialDirect(flow, host)
            }
        }

        /** Socket is connected and tunneled; answers the client's SYN. */
        private fun attachSocket(s: Socket, what: String) {
            synchronized(lock) {
                if (dead.get()) {
                    closeQuietly(s)
                    return
                }
                socket = s
                val flush = pending
                if (flush != null && flush.size() > 0) {
                    try {
                        s.getOutputStream().let { out ->
                            out.write(flush.toByteArray())
                            out.flush()
                            sentBytes += flush.size()
                        }
                    } catch (e: IOException) {
                        log("flush pending failed ${key.dstIp}:${key.dstPort}: ${e.message}")
                        closeQuietly(s)
                        socket = null
                        pending = null
                        return
                    }
                }
                pending = null
                relay = TcpRelay(
                    flow = key,
                    clientIsn = synSeq,
                    mtu = MTU,
                    sink = this,
                    emit = { packet -> writeTun(packet) }
                )
            }
            log("open TCP $what")
            thread(name = "hamsafar-tcp-read") { readUpstream(s) }
        }

        private fun readUpstream(s: Socket) {
            val buf = ByteArray(16384)
            try {
                val ins = s.getInputStream()
                while (!dead.get()) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    recvBytes += n
                    synchronized(lock) { relay?.onUpstreamData(buf, 0, n) }
                }
            } catch (_: IOException) {
            } finally {
                synchronized(lock) { relay?.onUpstreamClosed() }
                // Downstream EOF: our side is done; the client's FIN tears
                // down the relay and removeFlow closes the socket.
            }
        }

        // TcpRelay.Sink
        override fun write(data: ByteArray, off: Int, len: Int) {
            val s = socket
            if (s == null) {
                // No upstream yet: this is the sinkhole/SNI path, so keep the
                // client's bytes until the ClientHello names the real host.
                val p = pending
                if (p == null || p.size() > MAX_PENDING_BYTES) {
                    log("sinkhole flow gave up waiting for SNI ${key.dstIp}:${key.dstPort}")
                    sendRstToClient()
                    finishQuietly()
                    return
                }
                p.write(data, off, len)
                maybeDialPending()
                return
            }
            try {
                s.getOutputStream().let { out ->
                    out.write(data, off, len)
                    out.flush()
                    sentBytes += len
                }
            } catch (e: IOException) {
                log("upstream write failed: ${e.message}")
                sendRstToClient()
                finishQuietly()
            }
        }

        override fun close() {
            dead.set(true)
            synchronized(lock) {
                relay = null
                closeQuietly(socket)
                socket = null
            }
            removeFlow(this)
        }

        fun tick(nowMs: Long) {
            var done = false
            synchronized(lock) {
                val r = relay
                if (r != null) {
                    r.tick(nowMs)
                    done = r.closed
                }
            }
            if (done) {
                synchronized(lock) {
                    closeQuietly(socket)
                    socket = null
                }
                removeFlow(this)
            }
        }

        private fun sendRstToClient() {
            writeTun(
                IpPacket.buildRst(
                    srcIp = key.dstIp, dstIp = key.srcIp,
                    srcPort = key.dstPort, dstPort = key.srcPort,
                    seq = 0, ackNum = synSeq + 1
                )
            )
        }

        private fun finishQuietly() {
            dead.set(true)
            synchronized(lock) {
                closeQuietly(socket)
                socket = null
                relay = null
            }
            removeFlow(this)
        }
    }

    private fun removeFlow(flow: TcpFlow) {
        if (tcpFlows.remove(flow.key, flow)) bumpFlows(-1)
    }

    // ------------------------------------------------------------------ UDP

    private inner class UdpFlow(val key: FlowKey) {
        @Volatile
        private var lastActiveMs: Long = System.currentTimeMillis()
        private var socket: DatagramSocket? = null
        private val dead = AtomicBoolean(false)
        private var thread: Thread? = null
        private var loggedResolveFail = false

        fun start(firstPayload: ByteArray) {
            if (isSinkholeAddress(key.dstIp)) {
                log("drop suspect sinkhole udp ${key.dstIp}:${key.dstPort}")
                removeUdp(this)
                return
            }
            bumpFlows(1)
            val s = try {
                DatagramSocket()
            } catch (e: Exception) {
                log("udp socket failed: ${e.message}")
                removeUdp(this)
                return
            }
            if (!protectDatagram(s)) {
                log("protect() failed for udp socket")
                closeQuietly(s)
                removeUdp(this)
                return
            }
            socket = s
            thread = thread(name = "hamsafar-udp-${key.dstPort}") { loop(s) }
            send(firstPayload)
        }

        fun send(payload: ByteArray) {
            lastActiveMs = System.currentTimeMillis()
            val s = socket ?: return
            // Fake-DNS destinations are placeholders; the datagram must go to
            // the real name. Name resolution can block, so keep it off the
            // TUN reader thread.
            val name = fakeDns.reverseLookup(key.dstIp)
            if (name == null) sendTo(s, key.dstIp, payload)
            else dialers.execute { sendTo(s, name, payload) }
        }

        private fun sendTo(s: DatagramSocket, host: String, payload: ByteArray) {
            try {
                val addr = resolver.resolveAddress(host)
                if (addr == null) {
                    // One line per flow: a UDP stream would otherwise flood the log.
                    if (!loggedResolveFail) {
                        loggedResolveFail = true
                        log("udp $host unresolved, dropping datagrams")
                    }
                    return
                }
                s.send(DatagramPacket(payload, payload.size, addr, key.dstPort))
            } catch (e: IOException) {
                log("udp send failed: ${e.message}")
            }
        }

        private fun loop(s: DatagramSocket) {
            val buf = ByteArray(65535)
            try {
                while (!dead.get() && running.get()) {
                    val packet = DatagramPacket(buf, buf.size)
                    s.receive(packet)
                    lastActiveMs = System.currentTimeMillis()
                    val reply = IpPacket.buildUdp(
                        srcIp = key.dstIp, dstIp = key.srcIp,
                        srcPort = key.dstPort, dstPort = key.srcPort,
                        payload = buf, payloadOff = packet.offset, payloadLen = packet.length
                    )
                    writeTun(reply)
                }
            } catch (_: IOException) {
            } finally {
                removeUdp(this)
            }
        }

        fun idleFor(nowMs: Long): Long = nowMs - lastActiveMs

        fun close() {
            dead.set(true)
            closeQuietly(socket)
            thread?.interrupt()
            removeUdp(this)
        }
    }

    private fun removeUdp(flow: UdpFlow) {
        if (udpFlows.remove(flow.key, flow)) bumpFlows(-1)
    }

    // ------------------------------------------------------------------ DNS

    /**
     * Answers DNS to the fake server address. FAKE_IP: allocate a synthetic
     * A for A-queries, empty NOERROR for the rest. ROUTED: forward the raw
     * query to the configured upstream resolvers over protected sockets.
     */
    private fun answerDns(p: IpPacket.Parsed, dg: IpPacket.Udp, payload: ByteArray, raw: ByteArray) {
        val q = DnsCodec.parseQuery(raw, dg.payloadOffset, dg.payloadLength)
        if (q == null) {
            val head = raw.copyOfRange(dg.payloadOffset, minOf(raw.size, dg.payloadOffset + 24))
                .joinToString("") { "%02x".format(it) }
            log("dns-drop malformed len=${dg.payloadLength} head=$head")
            return
        }
        when (snapshot.settings.dnsMode) {
            DnsMode.FAKE_IP -> {
                val addr = if (q.type == DnsCodec.TYPE_A) fakeDns.resolve(q.name) else null
                log("dns ${q.name} type=${q.type} -> ${addr ?: "-"}")
                // DnsCodec works on the raw datagram starting at offset 0;
                // `payload` already starts there, but `q.endOffset` is an
                // absolute offset into the IP buffer. Rebase it.
                val localQ = q.copy(endOffset = q.endOffset - dg.payloadOffset)
                val resp = DnsCodec.buildResponse(payload, payload.size, localQ, addr, DNS_TTL_SEC)
                log("dns-ans ${q.name} t=${q.type} ip=${addr ?: "-"} size=${resp.size}")
                writeTun(
                    IpPacket.buildUdp(
                        srcIp = p.dstIp, dstIp = p.srcIp,
                        srcPort = 53, dstPort = dg.srcPort,
                        payload = resp
                    )
                )
            }

            DnsMode.ROUTED -> forwardDns(payload, p.dstIp, p.srcIp, dg.srcPort)
        }
    }

    private fun forwardDns(query: ByteArray, replyAddr: String, clientIp: String, clientPort: Int) {
        try {
            dialers.execute {
                for (server in upstreamDns) {
                    var s: DatagramSocket? = null
                    try {
                        s = DatagramSocket()
                        if (!protectDatagram(s)) continue
                        s.soTimeout = 3000
                        val addr = InetAddress.getByName(server)
                        s.send(DatagramPacket(query, query.size, addr, 53))
                        val buf = ByteArray(65535)
                        val resp = DatagramPacket(buf, buf.size)
                        s.receive(resp)
                        writeTun(
                            IpPacket.buildUdp(
                                srcIp = replyAddr, dstIp = clientIp,
                                srcPort = 53, dstPort = clientPort,
                                payload = buf, payloadOff = resp.offset, payloadLen = resp.length
                            )
                        )
                        return@execute
                    } catch (_: IOException) {
                        // try the next resolver
                    } finally {
                        closeQuietly(s)
                    }
                }
                log("all upstream DNS servers failed")
            }
        } catch (e: Exception) {
            log("dns forward rejected: ${e.message}")
        }
    }

    // ----------------------------------------------------------- maintenance

    private fun housekeepingLoop() {
        try {
            while (running.get()) {
                Thread.sleep(HOUSEKEEPING_MS)
                val now = System.currentTimeMillis()
                for (flow in tcpFlows.values) flow.tick(now)
                for (flow in udpFlows.values) {
                    if (flow.idleFor(now) > UDP_IDLE_MS) flow.close()
                }
                fakeDns.evictExpired(now)
                VpnStatus.setFlows(flowCountRef.get())
            }
        } catch (_: InterruptedException) {
        }
    }

    private fun bumpFlows(delta: Int) {
        VpnStatus.setFlows(flowCountRef.addAndGet(delta).coerceAtLeast(0))
    }

    private fun closeQuietly(c: Closeable?) {
        try {
            c?.close()
        } catch (_: IOException) {
        }
    }
}
