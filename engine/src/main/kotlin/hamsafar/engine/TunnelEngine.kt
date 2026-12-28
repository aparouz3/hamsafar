package hamsafar.engine

import hamsafar.domain.DnsMode
import hamsafar.domain.FakeDns
import hamsafar.domain.FlowInfo
import hamsafar.domain.ProxyProfile
import hamsafar.domain.ProxyType
import hamsafar.domain.RouteDecision
import hamsafar.domain.net.DnsCodec
import hamsafar.domain.net.FlowBudget
import hamsafar.domain.net.FlowKey
import hamsafar.domain.net.HostResolver
import hamsafar.domain.net.HttpConnect
import hamsafar.domain.net.IpPacket
import hamsafar.domain.net.ProxyDialException
import hamsafar.domain.net.Socks5
import hamsafar.domain.net.TcpRelay
import hamsafar.domain.net.WriteQueue
import hamsafar.domain.net.TlsSni
import java.io.Closeable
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
    private val device: PacketDevice,
    private val fakeDns: FakeDns,
    private val ownerResolver: FlowOwnerResolver,
    private val protector: SocketProtector,
    private val fakeDnsAddress: String,
    private val upstreamDns: List<String>,
    private val resolver: HostResolver,
    private val log: (String) -> Unit = {},
    /** Live flow count for the UI status; a no-op in tests. */
    private val onFlows: (Int) -> Unit = {}
) {
    companion object {
        const val MTU = 1500
        /** Client bytes held while the upstream dial is in flight. */
        private const val MAX_PENDING_BYTES = 65536
        /** Bounded SNI sniff in the new default mode (legacy waits forever). */
        private const val SNI_WAIT_MS = 400L
        private const val MAX_READ = 32767
        /**
         * TUN write queue depth. 2048 packets ≈ 2.8 MB worst case; the queue
         * used to be 512 and overflowed during large downloads, which then
         * killed flows with retransmit-limit.
         */
        private const val WRITE_QUEUE = 2048
        /** Shared cap on all per-flow send buffers (TcpRelay flow control). */
        private const val FLOW_BUDGET_BYTES = 4 * 1024 * 1024
        private const val DNS_TTL_SEC = 3600
        private const val UDP_IDLE_MS = 120_000L
        private const val HOUSEKEEPING_MS = 1_000L
        /** Direct/proxy dial timeout. v0.7.4 used 15 s per attempt, which read
         *  as a hang on dead sinkhole IPs; 7 s fails fast, still enough on 2G. */
        private const val DIAL_TIMEOUT_MS = 7_000
        private const val STATS_MS = 30_000L
        /** How long a profile whose dial failed is skipped for every flow. */
        private const val PROFILE_COOLDOWN_MS = 30_000L
        /** Backoff ceiling for a profile that keeps failing (30s→60s→120s). */
        private const val PROFILE_COOLDOWN_MAX_MS = 120_000L
        /** Short timeout while re-probing a profile whose cooldown ended. */
        private const val PROBE_TIMEOUT_MS = 3_000
        private fun isTlsPort(port: Int) = port == 443 || port == 8443
    }

    /** Counters printed every 30 s so the next device log is decisive. */
    private class Stats {
        @Volatile var dnsQueries = 0L
        @Volatile var fakeAnswers = 0L
        @Volatile var realAnswers = 0L
        @Volatile var sniRecoveries = 0L
        @Volatile var sinkholeFallbacks = 0L
        @Volatile var directDialFailures = 0L
        @Volatile var quicBlocks = 0L
        @Volatile var poisonedAnswers = 0L
        @Volatile var retransmits = 0L
        @Volatile var retransmitCloses = 0L
        @Volatile var bytesUp = 0L
        @Volatile var bytesDown = 0L
    }

    private val stats = Stats()
    private var lastStatsAt = System.currentTimeMillis()

    private val running = AtomicBoolean(false)
    private var v6DropCount = 0
    private val writeQueue = WriteQueue(WRITE_QUEUE)
    /** Shared send-buffer budget for every TcpRelay (bounded phone memory). */
    private val flowBudget = FlowBudget(FLOW_BUDGET_BYTES)
    private val lastQueueFullLogMs = java.util.concurrent.atomic.AtomicLong(0L)
    /** uid lookup cache for QUIC-block log lines (per destination:port). */
    private val quicUidCache = java.util.concurrent.ConcurrentHashMap<FlowKey, String>()

    /** profileId -> epoch ms until which the profile is skipped (shared by all flows). */
    private val profileCooldownUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** Consecutive failures per profile; drives the backoff length. */
    private val profileFailureCount = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** Single-flight gate: only one flow re-probes a profile after cooldown. */
    private val profileProbeGate: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val tcpFlows = ConcurrentHashMap<FlowKey, TcpFlow>()
    private val udpFlows = ConcurrentHashMap<FlowKey, UdpFlow>()
    // Dialing blocks on DNS resolution and the proxy handshake, so the pool
    // must absorb a browser's connection burst; 8 threads left SYNs queued
    // behind slow lookups and looked like "nothing connects". 48 so a burst
    // of fallback attempts never starves new flows.
    private val dialers: ExecutorService = Executors.newFixedThreadPool(48)
    // DNS forwarding and UDP sends have their own pool: queued behind
    // stalled TCP proxy dials they froze DNS for seconds, which made the
    // whole tunnel look dead while fallback was happening.
    private val auxNet: ExecutorService = Executors.newCachedThreadPool()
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
    fun openUpstream(host: String, port: Int, packageName: String? = null): Socket {
        require(port in 1..65535) { "port out of range: $port" }
        val literal = HostResolver.isIpLiteral(host)
        val flow = FlowInfo(
            protocol = FlowInfo.Protocol.TCP,
            srcIp = "127.0.0.1",
            dstIp = if (literal) host else "",
            srcPort = 0,
            dstPort = port,
            uid = -1,
            packageName = packageName,
            domain = if (literal) null else host.lowercase()
        )
        val snap = snapshot
        val decision = snap.route(flow)
        if (packageName != null) {
            log("decide lan=$packageName target=$host:$port route=${decisionLabel(decision)}")
        }
        try {
            when (decision) {
                RouteDecision.Block -> throw ProxyDialException("blocked by route")
                is RouteDecision.Proxy -> {
                    val chain = proxyChain(snap, decision)
                    if (chain.isEmpty()) {
                        throw ProxyDialException("proxy ${decision.profileId} missing/disabled")
                    }
                    return dialChain(chain, host, port, 0L, packageName ?: "-")
                }
                RouteDecision.Direct -> return openDirect(host, port)
            }
        } catch (e: Exception) {
            throw if (e is ProxyDialException) e else ProxyDialException(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Tries [chain] in order, respecting shared cooldowns and single-flight
     * re-probing so a dead primary only stalls one probe instead of every flow.
     */
    private fun dialChain(
        chain: List<ProxyProfile>,
        targetHost: String,
        targetPort: Int,
        flowId: Long,
        uidLabel: String
    ): Socket {
        var last: Exception? = null
        var skipped = 0
        for (profile in chain) {
            val coolingUntil = profileCooldownUntil[profile.id] ?: 0L
            val now = System.currentTimeMillis()
            var probing = false
            if (coolingUntil > now) {
                skipped++
                last = last ?: ProxyDialException("${profile.name} cooling down")
                continue
            } else if (coolingUntil > 0L) {
                // Cooldown just ended: one flow probes, the rest keep falling back.
                if (profileProbeGate.add(profile.id)) {
                    probing = true
                } else {
                    skipped++
                    last = last ?: ProxyDialException("${profile.name} probing")
                    continue
                }
            }
            val timeoutMs = if (probing) PROBE_TIMEOUT_MS else DIAL_TIMEOUT_MS
            try {
                val s = openViaProxy(profile, targetHost, targetPort, flowId, uidLabel, timeoutMs)
                if (coolingUntil > 0L) {
                    log("profile-health ${profile.name} alive (recovered)")
                }
                profileCooldownUntil.remove(profile.id)
                profileFailureCount.remove(profile.id)
                return s
            } catch (e: Exception) {
                last = e
                val streak = (profileFailureCount[profile.id] ?: 0) + 1
                profileFailureCount[profile.id] = streak
                val backoffMs = (PROFILE_COOLDOWN_MS shl (streak - 1).coerceAtMost(2))
                    .coerceAtMost(PROFILE_COOLDOWN_MAX_MS)
                profileCooldownUntil[profile.id] = System.currentTimeMillis() + backoffMs
                log(
                    "profile-health ${profile.name} dead reason=${healthReason(e)}" +
                        " (${e.message}) cooldown=${backoffMs / 1000}s"
                )
            } finally {
                if (probing) profileProbeGate.remove(profile.id)
            }
        }
        val suffix = if (skipped > 0) " (skipped $skipped cooling-down)" else ""
        throw ProxyDialException("all proxies failed: ${last?.message}$suffix")
    }

    /** Short reason for `profile-health`, from the exception type/message. */
    private fun healthReason(e: Exception): String {
        val msg = e.message.orEmpty()
        return when {
            e is java.net.SocketTimeoutException -> "timeout"
            msg.contains("refused", ignoreCase = true) -> "tcp-connect refused"
            msg.contains("authentication", ignoreCase = true) -> "socks-auth"
            msg.contains("socks5", ignoreCase = true) -> "socks-reply"
            msg.contains("proxy host", ignoreCase = true) -> "proxy-dns"
            else -> e.javaClass.simpleName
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
    private fun isSinkholeAddress(ip: String): Boolean = snapshot.isSinkhole(ip)

    /**
     * Connects to [profile] and completes the SOCKS5/HTTP handshake, logging
     * one `up-connect` line per attempt with the stage it reached, the SOCKS
     * reply / HTTP status, the elapsed time and the error. Without that line
     * a report saying "no dial errors" proved nothing.
     */
    private fun openViaProxy(
        profile: ProxyProfile,
        targetHost: String,
        targetPort: Int,
        flowId: Long = 0L,
        uidLabel: String = "-",
        timeoutMs: Int = DIAL_TIMEOUT_MS
    ): Socket {
        var s: Socket? = null
        val t0 = System.currentTimeMillis()
        var stage = "tcp"
        var reply = -1
        val trace: (String, Int) -> Unit = { name, code ->
            stage = name
            if (code >= 0) reply = code
        }
        try {
            s = newDialSocket()
            if (!protector.protect(s)) throw ProxyDialException("protect() failed for proxy socket")
            val addr = resolver.resolveAddress(profile.host)
                ?: throw ProxyDialException("cannot resolve proxy host ${profile.host}")
            s.connect(InetSocketAddress(addr, profile.port), timeoutMs)
            s.soTimeout = timeoutMs
            trace("tcp", -1)
            val ins = s.getInputStream()
            val outs = s.getOutputStream()
            when (profile.type) {
                ProxyType.SOCKS5 -> Socks5.handshake(ins, outs, profile, targetHost, targetPort, trace)
                ProxyType.HTTP -> HttpConnect.connect(ins, outs, profile, targetHost, targetPort, trace)
            }
            s.soTimeout = 0
            trace("ok", -1)
            log(
                "up-connect flow=$flowId uid=$uidLabel route=${profile.name}" +
                    " target=$targetHost:$targetPort stage=ok" +
                    " socksReply=${fmtReply(reply)} ms=${System.currentTimeMillis() - t0}"
            )
            return s
        } catch (e: Exception) {
            closeQuietly(s)
            log(
                "up-connect flow=$flowId uid=$uidLabel route=${profile.name}" +
                    " target=$targetHost:$targetPort stage=$stage" +
                    " socksReply=${fmtReply(reply)} ms=${System.currentTimeMillis() - t0}" +
                    " ok=no err=${e.javaClass.simpleName}: ${e.message}"
            )
            throw e
        }
    }

    /** Route decision as a single log token (`direct`, `proxy:<id>`, `block`). */
    private fun decisionLabel(decision: RouteDecision): String = when (decision) {
        RouteDecision.Block -> "block"
        RouteDecision.Direct -> "direct"
        is RouteDecision.Proxy -> "proxy:${decision.profileId}"
    }

    /** SOCKS reply as 0xNN, HTTP status as the number, "-" when unseen. */
    private fun fmtReply(reply: Int): String = when {
        reply < 0 -> "-"
        reply > 0xFF -> reply.toString()
        else -> "0x%02x".format(reply)
    }

    /** Protected direct socket to [host]:[port]. */
    private fun openDirect(host: String, port: Int): Socket {
        var s: Socket? = null
        try {
            s = newDialSocket()
            if (!protector.protect(s)) throw IOException("protect() failed for direct socket")
            val addr = resolver.resolveAddress(host)
                ?: throw ProxyDialException("cannot resolve $host")
            if (snapshot.isSinkhole(addr.hostAddress ?: "")) {
                // The name resolved to the ISP sinkhole: dialing it can only
                // time out. Fail with the real reason instead.
                throw ProxyDialException("poisoned answer for $host (${addr.hostAddress})")
            }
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
        auxNet.shutdownNow()
        try {
            device.close()
        } catch (_: IOException) {
        }
        flowCountRef.set(0)
    }

    // ------------------------------------------------------------------ TUN

    private fun readLoop() {
        val buf = ByteArray(MAX_READ)
        try {
            while (running.get()) {
                val n = device.read(buf)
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

        val flow = TcpFlow(key, seg.seq, seg.options)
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

        if (dg.dstPort == 443 && snapshot.settings.blockQuic) {
            // QUIC cannot be carried until real UDP-over-proxy exists; blocking
            // makes Chrome/YouTube fall back to TCP within a second or two.
            stats.quicBlocks++
            if (stats.quicBlocks <= 5 || stats.quicBlocks % 100 == 0L) {
                val key = FlowKey(p.srcIp, dg.srcPort, p.dstIp, dg.dstPort, IpPacket.PROTO_UDP)
                val uid = quicUidCache.getOrPut(key) {
                    val owner = ownerResolver.resolve(FlowInfo.Protocol.UDP, p.srcIp, dg.srcPort, p.dstIp, dg.dstPort)
                    ownerLabel(owner)
                }
                log("quic block ${p.dstIp}:443 $uid (total=${stats.quicBlocks})")
            }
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

    private fun writeTun(packet: ByteArray): Boolean {
        return writeQueue.offer(packet)
    }

    private fun writeLoop() {
        try {
            val batch = ArrayList<ByteArray>(64)
            while (running.get()) {
                batch.clear()
                // Batch: one blocking poll, then drain what is already queued.
                val first = writeQueue.poll(500) ?: continue
                batch.add(first)
                writeQueue.drainTo(batch)
                for (packet in batch) device.write(packet, 0, packet.size)
                device.flush()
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
        val owner = ownerResolver.resolve(protocol, key.srcIp, key.srcPort, key.dstIp, key.dstPort)
        val domain = fakeDns.reverseLookup(key.dstIp)
        return FlowInfo(
            protocol = protocol,
            srcIp = key.srcIp,
            dstIp = key.dstIp,
            srcPort = key.srcPort,
            dstPort = key.dstPort,
            uid = owner.uid,
            packageName = owner.appId,
            domain = domain
        )
    }

    /** `uid=10021 (com.app)` on Android, `exe=chrome.exe` on Windows. */
    private fun ownerLabel(owner: FlowOwner): String = when {
        owner.uid >= 0 && owner.appId != null -> "uid=${owner.uid} (${owner.appId})"
        owner.uid >= 0 -> "uid=${owner.uid}"
        owner.appId != null -> "exe=${owner.appId.removePrefix("exe:")}"
        else -> "uid=unknown"
    }

    private fun hostFor(key: FlowKey): String = fakeDns.reverseLookup(key.dstIp) ?: key.dstIp

    // ------------------------------------------------------------------ TCP

    /** Monotonic flow ids make every log line of one flow correlatable. */
    private val nextFlowId = java.util.concurrent.atomic.AtomicLong(1L)
    /** Success lines per (uid, host) are kept for the first N flows only. */
    private val loggedSuccess = ConcurrentHashMap<String, Int>()
    private val FIRST_SUCCESS_PER_HOST = 3

    private inner class TcpFlow(
        val key: FlowKey,
        private val synSeq: Int,
        /** Client's SYN options, needed for the window-scale handshake. */
        private val clientSynOptions: ByteArray = ByteArray(0)
    ) : TcpRelay.Sink {
        /** Stable id for correlating all log lines of this flow. */
        val id: Long = nextFlowId.getAndIncrement()
        /**
         * One ISN for the whole flow. TcpRelay used to pick a random ISN per
         * instance; the SNI-wait path builds relay #1 (before dial) and
         * relay #2 (after dial) and the client accepted relay #1's SYN-ACK,
         * so every byte relay #2 sent had an out-of-window seq and the
         * kernel silently dropped it: connected, uploads fine, downloads
         * dead. Every relay for this flow must use this value.
         */
        private val ourIsn: Int = kotlin.random.Random.nextInt()
        private val createdAtMs = System.currentTimeMillis()
        private var firstByteMs = -1L
        private var firstUpHex: String? = null
        private var closeReason = "error"
        private var closedLogged = false
        private val lock = Any()
        private var relay: TcpRelay? = null
        private var socket: Socket? = null
        private val dead = AtomicBoolean(false)
        private var sentBytes = 0L
        private var recvBytes = 0L

        /** Bytes the client sent before the upstream dial finished. */
        private var pending: java.io.ByteArrayOutputStream? = null
        private var pendingDialStarted = false
        /**
         * True when the pending buffer was opened to read the SNI of a
         * real-IP flow (not a sinkhole). A non-TLS ClientHello then falls
         * back to routing by IP instead of an RST.
         */
        private var pendingBySni = false
        /** Epoch ms after which a bounded SNI sniff gives up and routes by IP. */
        private var sniWaitUntilMs = 0L
        /** Buffered DNS-over-TCP stream when the flow targets the fake resolver. */
        private var dnsTcp: java.io.ByteArrayOutputStream? = null

        fun start() {
            bumpFlows(1)
            // Answer the client's SYN immediately and buffer its first bytes:
            // dialing (up to 7 s per proxy) before the SYN-ACK made the client
            // retransmit its SYN once a second, and a relay built after the
            // dial then dropped everything the client had already sent.
            synchronized(lock) {
                if (dead.get()) return
                pending = java.io.ByteArrayOutputStream(8192)
                ensureRelayLocked()
            }
            try {
                dialers.execute { dial() }
            } catch (e: Exception) {
                closeReason = "dial-rejected"
                log("dial rejected: ${e.message}")
                sendRstToClient()
                finishQuietly()
            }
        }

        /** Creates the single relay for this flow if it does not exist yet. */
        private fun ensureRelayLocked() {
            if (relay != null) return
            relay = TcpRelay(
                flow = key,
                clientIsn = synSeq,
                initialSeq = ourIsn,
                mtu = MTU,
                sink = this,
                emit = { packet -> writeTun(packet) },
                budget = flowBudget,
                clientSynOptions = clientSynOptions
            )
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
            val source = if (flow.domain != null) "fake-map" else "none"
            log(
                "decide flow=$id ${flow.dstIp}:${flow.dstPort}" +
                    " domain=${flow.domain ?: "-"} src=$source" +
                    (if (flow.uid >= 0) " uid=${flow.packageName ?: flow.uid}" else " uid=?") +
                    " -> ${explained.decision}" +
                    (explained.routeId?.let { " route=$it" } ?: "") +
                    (if (explained.globalExclusion) " global-exclusion" else "") +
                    " matched=${snapshot.router().matchedLabel(explained)}" +
                    (if (explained.skippedLabels.isEmpty()) "" else
                        " skipped=" + explained.skippedLabels.joinToString(",")) +
                    (if (explained.poisonedDestination) " poisoned-dest" else "")
            )
            if (key.dstIp == fakeDnsAddress) {
                if (key.dstPort == 53) {
                    // Plain DNS over TCP (RFC 1035 4.2.2): answer locally.
                    log("dns-tcp open ${flow.dstIp}:53 uid=${flow.uid} client:${key.srcPort}")
                    startDnsTcp()
                } else {
                    // Private DNS (DoT 853) and anything else pointed at the
                    // fake resolver: RST at once so Android falls back to
                    // plain DNS instead of waiting on a silent drop.
                    log("dns-fastfail ${flow.dstIp}:${flow.dstPort} uid=${flow.uid} (RST)")
                    closeReason = "dns-fastfail"
                    sendRstToClient()
                    finishQuietly()
                }
                return
            }
            if (isSinkholeAddress(key.dstIp)) {
                if (key.dstPort == 443 || key.dstPort == 8443 || key.dstPort == 80) {
                    // DNS for this host was poisoned (ISP intercept). Do not RST:
                    // read the TLS ClientHello or HTTP Host and dial it instead.
                    log("sinkhole SNI wait flow=$id ${flow.dstIp}:${flow.dstPort} uid=${flow.uid}")
                    pendingBySni = true
                    startPendingSni()
                } else {
                    closeReason = "sinkhole-non-tls"
                    log("drop suspect sinkhole flow=$id ${flow.dstIp}:${flow.dstPort} uid=${flow.uid}")
                    sendRstToClient()
                    finishQuietly()
                }
                return
            }
            if (flow.domain == null && HostResolver.isFakeIp(key.dstIp)) {
                // Fake-pool address with no live mapping (a restart cleared the
                // map): dialing 198.18.x.x only burns the 7 s timeout. RST now
                // so the client retries with fresh DNS.
                log("stale fake ${flow.dstIp}:${flow.dstPort} uid=${flow.uid} (RST)")
                closeReason = "stale-fake"
                sendRstToClient()
                finishQuietly()
                return
            }
            if (flow.domain == null && (isTlsPort(key.dstPort) || key.dstPort == 80) && snapshot.needsSni(flow)) {
                // Real-IP destination and a domain-scoped include could apply:
                // the route depends on the SNI, which only the ClientHello
                // carries. Buffer it, then route by host. Legacy mode waits
                // indefinitely; the default gives the client SNI_WAIT_MS and
                // then routes by IP so a broken hello cannot stall the flow.
                log("sni wait flow=$id ${flow.dstIp}:${flow.dstPort} uid=${flow.uid} (domain rules in play)")
                pendingBySni = true
                if (!snapshot.settings.legacySniWait) sniWaitUntilMs = System.currentTimeMillis() + SNI_WAIT_MS
                startPendingSni()
                return
            }
            connect(flow, explained)
        }

        /** Applies [explained] to a flow: proxy chain, direct, or block. */
        private fun connect(flow: FlowInfo, explained: hamsafar.domain.RouteExplanation) {
            // A provider app's own upstream traffic must never re-enter the
            // tunnel routed at its own proxy (chained proxy / retry storm).
            val pkg = flow.packageName
            if (pkg != null && snapshot.disallowedPackages().contains(pkg)) {
                log("app-excluded flow=$id uid=$pkg target=${flow.dstIp}:${flow.dstPort} -> direct")
                dialDirect(flow)
                return
            }
            when (val decision = explained.decision) {
                RouteDecision.Block -> {
                    closeReason = "blocked"
                    log("block TCP flow=$id ${flow.dstIp}:${flow.dstPort} uid=${flow.uid}")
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
        private fun dialProxy(
            chain: List<ProxyProfile>,
            flow: FlowInfo,
            target: String = hostFor(key),
        ) {
            // A flow produced by the very app that provides a proxy would be
            // fed back into that proxy: a loop, not a route.
            val usable = chain.filter { profile ->
                if (flow.packageName != null && profile.providerApp == flow.packageName) {
                    log(
                        "loop-suspect flow=$id uid=${flow.packageName} route=${profile.name}" +
                            " target=$target (provider app traffic, forcing direct)"
                    )
                    false
                } else true
            }
            if (usable.isEmpty()) {
                closeReason = "loop-suspect"
                log("loop-suspect flow=$id target=$target -> direct (no non-loop proxy in chain)")
                dialDirect(flow)
                return
            }
            val s = try {
                dialChain(usable, target, key.dstPort, id, flow.packageName ?: flow.uid.toString())
            } catch (e: Exception) {
                log("all proxies failed flow=$id ${flow.dstIp}:${flow.dstPort}: ${e.message}")
                if (snapshot.settings.killSwitch) {
                    closeReason = "all-proxies-failed"
                    sendRstToClient()
                    finishQuietly()
                } else {
                    log("falling back to direct ${flow.dstIp}:${flow.dstPort}")
                    dialDirect(flow, target)
                }
                return
            }
            attachSocket(
                s,
                "proxy ${usable.joinToString("+") { it.name }} target=$target dst=${flow.dstIp}:${flow.dstPort}"
            )
        }

        private fun dialDirect(flow: FlowInfo, target: String = hostFor(key)) {
            var s: Socket? = null
            try {
                s = newDialSocket()
                if (!protector.protect(s)) throw IOException("protect() failed for direct socket")
                // In fake-DNS mode the client dialed a 198.18.x.x placeholder;
                // the socket must connect to the real name, not the placeholder.
                // The system resolver is fake while this VPN owns the network,
                // so names go through the protected resolver, never getByName.
                val directAddr = resolver.resolveAddress(target)
                    ?: throw ProxyDialException("cannot resolve $target")
                val resolved = directAddr.hostAddress ?: ""
                if (snapshot.isSinkhole(resolved)) {
                    // Poisoned answer for `target`: dialing it only burns the
                    // timeout. Apply the poisoned-DNS fallback instead.
                    val fb = if (snapshot.settings.poisonedDnsFallback) {
                        snapshot.firstEnabledProxy()
                    } else null
                    if (fb != null) {
                        closeQuietly(s)
                        stats.sinkholeFallbacks++
                        log("poison-fallback $target -> ${fb.name} (resolved $resolved)")
                        dialProxy(listOf(fb), flow, target)
                        return
                    }
                    throw ProxyDialException("poisoned answer for $target ($resolved), no proxy")
                }
                s.connect(InetSocketAddress(directAddr, key.dstPort), DIAL_TIMEOUT_MS)
                s.soTimeout = 0
                log(
                    "up-connect flow=$id uid=${flow.packageName ?: flow.uid} route=direct" +
                        " target=$target:${key.dstPort} stage=ok ms=0"
                )
                attachSocket(s, "direct target=$target dst=${flow.dstIp}:${flow.dstPort}")
            } catch (e: Exception) {
                closeQuietly(s)
                stats.directDialFailures++
                log(
                    "up-connect flow=$id uid=${flow.packageName ?: flow.uid} route=direct" +
                        " target=$target:${key.dstPort} stage=tcp ok=no err=${e.javaClass.simpleName}: ${e.message}"
                )
                log("direct dial failed ${flow.dstIp}:${flow.dstPort} target=$target: ${e.message}")
                closeReason = "direct-fail"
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
                if (pending == null) pending = java.io.ByteArrayOutputStream(8192)
                ensureRelayLocked()
            }
        }

        /** DNS over TCP to the fake resolver: no upstream socket at all. */
        private fun startDnsTcp() {
            synchronized(lock) {
                if (dead.get()) return
                dnsTcp = java.io.ByteArrayOutputStream(1024)
                ensureRelayLocked()
            }
        }

        /** Length-prefixed DNS-over-TCP framing, answered in-process. */
        private fun pumpDnsTcp() {
            val b = dnsTcp ?: return
            val data = b.toByteArray()
            if (data.size < 2) return
            val msgLen = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
            if (msgLen <= 0 || msgLen > 4096) {
                log("dns-tcp bad frame len=$msgLen client:${key.srcPort}")
                sendRstToClient()
                finishQuietly()
                return
            }
            if (data.size < 2 + msgLen) return
            val msg = data.copyOfRange(2, 2 + msgLen)
            val answer = buildFakeDnsAnswer(msg, 0, msg.size, "tcp")
            if (answer == null) {
                // Malformed query or ROUTED mode: no answer can be built.
                dnsTcp = null
                sendRstToClient()
                finishQuietly()
                return
            }
            val framed = ByteArray(2 + answer.size)
            framed[0] = ((answer.size shr 8) and 0xFF).toByte()
            framed[1] = (answer.size and 0xFF).toByte()
            answer.copyInto(framed, 2)
            dnsTcp = null
            relay?.let { r ->
                r.onUpstreamData(framed, 0, framed.size)
                r.onUpstreamClosed()
            }
        }

        /** Called under [lock] for every client byte while no socket exists. */
        private fun maybeDialPending() {
            if (pendingDialStarted) return
            if (!pendingBySni) return
            val p = pending ?: return
            val buf = p.toByteArray()
            when (val r = TlsSni.parse(buf, buf.size)) {
                is TlsSni.Result.Found -> {
                    pendingDialStarted = true
                    sniWaitUntilMs = 0L
                    if (r.ech) {
                        // Outer SNI on an ECH ClientHello is a public cover
                        // name (e.g. cloudflare-ech.com), not the real site.
                        // Do not route by it: fall back to the fake-map/IP.
                        log("ech-detected flow=$id outer=${r.name} ${key.dstIp}:${key.dstPort} client:${key.srcPort} (routing by IP)")
                        launchDialNoDomain()
                    } else {
                        log("sni flow=$id ${r.name} from ${key.dstIp}:${key.dstPort} client:${key.srcPort}")
                        try {
                            dialers.execute { dialPendingHost(r.name) }
                        } catch (e: Exception) {
                            closeReason = "dial-rejected"
                            log("dial rejected: ${e.message}")
                            sendRstToClient()
                            finishQuietly()
                        }
                    }
                    return
                }

                TlsSni.Result.Incomplete -> return

                TlsSni.Result.NotTls -> {
                    // On non-TLS flows (plain HTTP on port 80, etc.), try
                    // reading the HTTP Host header before giving up on a name.
                    when (val h = hamsafar.domain.net.HttpHost.parse(buf, buf.size)) {
                        is hamsafar.domain.net.HttpHost.Result.Found -> {
                            pendingDialStarted = true
                            sniWaitUntilMs = 0L
                            log("http-host flow=$id ${h.host} from ${key.dstIp}:${key.dstPort} client:${key.srcPort}")
                            try {
                                dialers.execute { dialPendingHost(h.host) }
                            } catch (e: Exception) {
                                closeReason = "dial-rejected"
                                sendRstToClient()
                                finishQuietly()
                            }
                            return
                        }
                        hamsafar.domain.net.HttpHost.Result.Incomplete -> return
                        hamsafar.domain.net.HttpHost.Result.NotHttp -> Unit
                    }
                    if (pendingBySni) {
                        // Real-IP flow that was neither TLS nor HTTP/1.x: route by IP.
                        log("sni miss flow=$id ${key.dstIp}:${key.dstPort} client:${key.srcPort} (not TLS/HTTP)")
                        pendingDialStarted = true
                        sniWaitUntilMs = 0L
                        launchDialNoDomain()
                    } else {
                        closeReason = "sinkhole-not-tls"
                        log("sinkhole flow not TLS flow=$id ${key.dstIp}:${key.dstPort} client:${key.srcPort}")
                        sendRstToClient()
                        finishQuietly()
                    }
                }
            }
        }

        private fun launchDialNoDomain() {
            try {
                dialers.execute { dialNoDomain() }
            } catch (e: Exception) {
                closeReason = "dial-rejected"
                log("dial rejected: ${e.message}")
                sendRstToClient()
                finishQuietly()
            }
        }

        /** Dials the host recovered from the ClientHello, then flushes pending bytes. */
        private fun dialPendingHost(host: String) {
            if (dead.get()) return
            val flow = flowInfo(key, FlowInfo.Protocol.TCP).copy(domain = host)
            val explained = snapshot.explain(flow)
            stats.sniRecoveries++
            val matched = snapshot.router().matchedLabel(explained)
            log(
                "decide host $host ${flow.dstIp}:${flow.dstPort}" +
                    " src=sni uid=${flow.packageName ?: flow.uid}" +
                    " -> ${explained.decision}" +
                    (explained.routeId?.let { " route=$it" } ?: "") +
                    " matched=$matched" +
                    (if (explained.skippedLabels.isEmpty()) "" else
                        " skipped=" + explained.skippedLabels.joinToString(",")) +
                    (if (explained.poisonedDestination) " poisoned-dest" else "")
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

                RouteDecision.Direct -> {
                    if (snapshot.isSinkhole(key.dstIp)) {
                        // The real name is known but the route says DIRECT. The
                        // TUN destination is a dead sinkhole, so a direct dial
                        // can never work; prefer the poisoned-DNS fallback.
                        val fb = if (snapshot.settings.poisonedDnsFallback) {
                            snapshot.firstEnabledProxy()
                        } else null
                        if (fb != null) {
                            stats.sinkholeFallbacks++
                            log("poison-fallback $host -> ${fb.name} (direct to sinkhole refused)")
                            dialProxy(listOf(fb), flow, host)
                        } else {
                            log("poison-direct refused $host: no proxy for fallback")
                            sendRstToClient()
                            finishQuietly()
                        }
                    } else {
                        dialDirect(flow, host)
                    }
                }
            }
        }

        /** SNI sniff found no TLS/SNI: route the flow by destination IP. */
        private fun dialNoDomain() {
            if (dead.get()) return
            val flow = flowInfo(key, FlowInfo.Protocol.TCP)
            val explained = snapshot.explain(flow)
            val matched = snapshot.router().matchedLabel(explained)
            log(
                "decide by-ip ${flow.dstIp}:${flow.dstPort}" +
                    " uid=${flow.packageName ?: flow.uid}" +
                    " -> ${explained.decision}" +
                    (explained.routeId?.let { " route=$it" } ?: "") +
                    " matched=$matched" +
                    (if (explained.skippedLabels.isEmpty()) "" else
                        " skipped=" + explained.skippedLabels.joinToString(","))
            )
            connect(flow, explained)
        }

        /** Socket is connected and tunneled; flushes any bytes the client already sent. */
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
                        closeReason = "flush-failed"
                        log("flush pending failed flow=$id ${key.dstIp}:${key.dstPort}: ${e.message}")
                        closeQuietly(s)
                        socket = null
                        pending = null
                        sendRstToClient()
                        finishQuietly()
                        return
                    }
                }
                pending = null
                ensureRelayLocked()
            }
            val r = synchronized(lock) { relay }
            val flowKey = "${flowUidLabel()}@${hostFor(key)}"
            val count = loggedSuccess.compute(flowKey) { _, v -> (v ?: 0) + 1 } ?: 1
            if (count <= FIRST_SUCCESS_PER_HOST) {
                log(
                    "open TCP flow=$id $what" +
                        " wnd=${r?.advertisedWindow() ?: "-"} scale=${r?.windowScaleOut() ?: "-"}"
                )
            }
            thread(name = "hamsafar-tcp-read") { readUpstream(s) }
        }

        private fun flowUidLabel(): String {
            val owner = ownerResolver.resolve(FlowInfo.Protocol.TCP, key.srcIp, key.srcPort, key.dstIp, key.dstPort)
            return owner.appId ?: if (owner.uid >= 0) owner.uid.toString() else "?"
        }

        private fun readUpstream(s: Socket) {
            val buf = ByteArray(16384)
            try {
                val ins = s.getInputStream()
                while (!dead.get()) {
                    // Backpressure (v0.7.14): only read what the relay and the
                    // shared budget can already accept. A slow TUN therefore
                    // lets the socket buffer fill and the server's TCP window
                    // closes, instead of us dropping packets into a full queue.
                    val space = synchronized(lock) { relay?.writableSpace() ?: 0 }
                    if (space <= 0) {
                        try {
                            Thread.sleep(5)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return
                        }
                        continue
                    }
                    val n = ins.read(buf, 0, minOf(space, buf.size))
                    if (n < 0) {
                        if (closeReason == "error") closeReason = "upstream-fin"
                        break
                    }
                    if (n == 0) continue
                    if (firstByteMs < 0) {
                        firstByteMs = System.currentTimeMillis() - createdAtMs
                        firstUpHex = buf.copyOfRange(0, minOf(n, 16))
                            .joinToString("") { "%02x".format(it) }
                    }
                    recvBytes += n
                    stats.bytesDown += n
                    synchronized(lock) { relay?.onUpstreamData(buf, 0, n) }
                }
            } catch (e: IOException) {
                if (closeReason == "error") {
                    closeReason = if (e.message?.contains("reset", ignoreCase = true) == true) "upstream-rst" else "error"
                }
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
                val dt = dnsTcp
                if (dt != null) {
                    if (dt.size() > 8192) {
                        log("dns-tcp buffer overflow client:${key.srcPort}")
                        sendRstToClient()
                        finishQuietly()
                        return
                    }
                    dt.write(data, off, len)
                    pumpDnsTcp()
                    return
                }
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
                if (pendingBySni) maybeDialPending()
                return
            }
            try {
                s.getOutputStream().let { out ->
                    out.write(data, off, len)
                    out.flush()
                    sentBytes += len
                    stats.bytesUp += len
                }
            } catch (e: IOException) {
                log("upstream write failed flow=$id: ${e.message}")
                closeReason = "upstream-write-error"
                sendRstToClient()
                finishQuietly()
            }
        }

        override fun closeReason(reason: String) {
            closeReason = reason
            close()
        }

        override fun close() {
            dead.set(true)
            synchronized(lock) {
                relay?.discardBuffer()
                relay = null
                closeQuietly(socket)
                socket = null
            }
            logCloseIfNeeded()
            removeFlow(this)
        }

        fun tick(nowMs: Long) {
            var done = false
            var expired = false
            synchronized(lock) {
                if (sniWaitUntilMs > 0 && nowMs >= sniWaitUntilMs && !pendingDialStarted && socket == null) {
                    sniWaitUntilMs = 0
                    pendingDialStarted = true
                    expired = true
                }
                val r = relay
                if (r != null) {
                    r.tick(nowMs)
                    done = r.closed
                }
            }
            if (expired) {
                log("sni wait timeout flow=$id ${key.dstIp}:${key.dstPort} (routing by IP)")
                try {
                    dialers.execute { dialNoDomain() }
                } catch (e: Exception) {
                    closeReason = "dial-rejected"
                    sendRstToClient()
                    finishQuietly()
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
                relay?.discardBuffer()
                relay = null
            }
            logCloseIfNeeded()
            removeFlow(this)
        }

        private fun logCloseIfNeeded() {
            if (closedLogged) return
            closedLogged = true
            val durMs = System.currentTimeMillis() - createdAtMs
            val fb = if (firstByteMs >= 0) firstByteMs.toString() else "-"
            val hex = if (recvBytes > 0 && durMs <= 2000 && firstUpHex != null) " head=$firstUpHex" else ""
            // Keep failed/silent/short flows always; collapse repeated long
            // healthy flows so the ring buffer isn't flooded.
            val interesting = (sentBytes > 0 && recvBytes == 0L) ||
                closeReason !in setOf("client-fin", "upstream-fin") ||
                durMs <= 2000
            val r = synchronized(lock) { relay }
            val rt = r?.retransmits ?: 0L
            val qd = r?.queueDrops ?: 0L
            if (closeReason == "retransmit-limit") stats.retransmitCloses++
            stats.retransmits += rt
            if (interesting) {
                log(
                    "flow-close flow=$id reason=$closeReason up=$sentBytes down=$recvBytes " +
                        "durMs=$durMs firstByteMs=$fb retransmits=$rt queueDrops=$qd$hex"
                )
            }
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
            if (!protector.protect(s)) {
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
            else auxNet.execute { sendTo(s, name, payload) }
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
        stats.dnsQueries++
        when (snapshot.settings.dnsMode) {
            DnsMode.FAKE_IP -> {
                val resp = buildFakeDnsAnswer(payload, 0, payload.size, "udp") ?: return
                writeTun(
                    IpPacket.buildUdp(
                        srcIp = p.dstIp, dstIp = p.srcIp,
                        srcPort = 53, dstPort = dg.srcPort,
                        payload = resp
                    )
                )
            }

            DnsMode.ROUTED -> {
                val q = DnsCodec.parseQuery(payload, 0, payload.size)
                if (q != null && q.type == DnsCodec.TYPE_AAAA) {
                    val empty = DnsCodec.buildResponse(payload, payload.size, q, null, DNS_TTL_SEC)
                    log("dns-ans ${q.name} t=28 -> - [aaaa->empty] ch=udp")
                    writeTun(
                        IpPacket.buildUdp(
                            srcIp = p.dstIp, dstIp = p.srcIp,
                            srcPort = 53, dstPort = dg.srcPort,
                            payload = empty
                        )
                    )
                    return
                }
                forwardDns(payload, p.dstIp, p.srcIp, dg.srcPort, q?.name, q?.type)
            }
        }
    }

    /**
     * Builds the fake-DNS answer for one query message in [payload]
     * ([offset], [length]). Every A query gets a fake IP from 198.18.0.0/15
     * (the domain is remembered there and the route is decided by name);
     * AAAA gets an empty NOERROR so apps go IPv4 at once. Returns null when
     * the message cannot be parsed — every outcome is logged as `dns-ans`
     * or `dns-fail` so the device log is decisive.
     */
    /**
     * True when [name] can never be claimed by a proxy (any app), so ROUTED
     * DNS can leave its real A record intact. v0.7.14 delegates to the
     * router: a DNS query has no uid, so app-only and full-include proxy
     * entries force a fake IP even when the domain-only decision said DIRECT
     * (E2/E3).
     */
    private fun keepsRealAnswer(name: String, ip: String): Boolean =
        !snapshot.router().needsFakeIp(name, ip)

    private fun buildFakeDnsAnswer(payload: ByteArray, offset: Int, length: Int, channel: String): ByteArray? {
        val q = DnsCodec.parseQuery(payload, offset, length)
        if (q == null) {
            val head = payload.copyOfRange(offset, minOf(payload.size, offset + 24))
                .joinToString("") { "%02x".format(it) }
            log("dns-fail malformed ch=$channel len=$length head=$head")
            return null
        }
        // DnsCodec works on a buffer starting at 0; rebase both the message
        // and `q.endOffset`, which points into the original buffer.
        val msg = payload.copyOfRange(offset, offset + length)
        val localQ = q.copy(endOffset = q.endOffset - offset)
        val addr = if (q.type == DnsCodec.TYPE_A) fakeDns.resolve(q.name) else null
        val resp = DnsCodec.buildResponse(msg, msg.size, localQ, addr, DNS_TTL_SEC)
        val tag = when {
            addr != null -> "fake"
            q.type == DnsCodec.TYPE_A -> "nxdomain"
            else -> "empty"
        }
        if (addr != null) stats.fakeAnswers++
        log("dns-ans ${q.name} t=${q.type} -> ${addr ?: "-"} [$tag] ch=$channel")
        return resp
    }

    private fun forwardDns(
        query: ByteArray,
        replyAddr: String,
        clientIp: String,
        clientPort: Int,
        name: String? = null,
        type: Int? = null
    ) {
        try {
            auxNet.execute {
                for (server in upstreamDns) {
                    var s: DatagramSocket? = null
                    try {
                        s = DatagramSocket()
                        if (!protector.protect(s)) continue
                        s.soTimeout = 3000
                        val addr = InetAddress.getByName(server)
                        s.send(DatagramPacket(query, query.size, addr, 53))
                        val buf = ByteArray(65535)
                        val resp = DatagramPacket(buf, buf.size)
                        s.receive(resp)
                        val firstIp = runCatching {
                            DnsCodec.parseIps(buf, resp.length).firstOrNull()
                        }.getOrNull()
                        var tag = when {
                            firstIp == null -> "no-answer"
                            hamsafar.domain.Sinkhole.isPoisonedAnswer(name, firstIp) ||
                                snapshot.isSinkholeV6(firstIp) -> "poisoned"
                            else -> "real"
                        }
                        var payloadBytes: ByteArray = buf
                        var payloadOff = resp.offset
                        var payloadLen = resp.length
                        var shown = firstIp ?: "-"
                        // Domain knowledge must not depend on sniffing the
                        // ClientHello: a real answer for a proxied domain is
                        // rewritten to a fake IP so every later flow already
                        // knows its name. DIRECT/excluded names keep the real
                        // answer. AAAA is always empty NOERROR: the data plane
                        // is IPv4-only and a real AAAA makes apps try IPv6
                        // first, hit the drop rule below and stall.
                        if (name != null && (tag == "real" || tag == "no-answer")) {
                            val q2 = DnsCodec.parseQuery(query, 0, query.size)
                            val qtype = type ?: q2?.type
                            if (qtype == DnsCodec.TYPE_AAAA && q2 != null) {
                                val empty = DnsCodec.buildResponse(query, query.size, q2, null, DNS_TTL_SEC)
                                payloadBytes = empty
                                payloadOff = 0
                                payloadLen = empty.size
                                shown = "-"
                                tag = "aaaa->empty"
                            } else if (tag == "real" && qtype == DnsCodec.TYPE_A && q2 != null && !keepsRealAnswer(name, shown)) {
                                val fake = fakeDns.resolve(name)
                                if (fake != null) {
                                    val rebuilt = DnsCodec.buildResponse(query, query.size, q2, fake, DNS_TTL_SEC)
                                    payloadBytes = rebuilt
                                    payloadOff = 0
                                    payloadLen = rebuilt.size
                                    shown = fake
                                    tag = "a->fake"
                                    stats.fakeAnswers++
                                }
                            }
                        }
                        // ROUTED mode used to hand poisoned answers straight to
                        // the app: everything blocked collapsed to the sinkhole
                        // IP and only SNI recovery could save the flow. Rewrite
                        // poisoned answers instead: A -> fake IP (the domain is
                        // then known at connect time), AAAA -> empty NOERROR
                        // (the data plane is IPv4-only and a poisoned AAAA makes
                        // apps try an unreachable IPv6 first).
                        if (tag == "poisoned" && name != null) {
                            val q2 = DnsCodec.parseQuery(query, 0, query.size)
                            if (q2 != null) {
                                val qtype = type ?: q2.type
                                if (qtype == DnsCodec.TYPE_A) {
                                    val fake = fakeDns.resolve(name)
                                    if (fake != null) {
                                        val rebuilt = DnsCodec.buildResponse(
                                            query, query.size, q2, fake, DNS_TTL_SEC
                                        )
                                        payloadBytes = rebuilt
                                        payloadOff = 0
                                        payloadLen = rebuilt.size
                                        shown = fake
                                        tag = "poisoned->fake"
                                        stats.fakeAnswers++
                                    }
                                } else {
                                    val empty = DnsCodec.buildResponse(
                                        query, query.size, q2, null, DNS_TTL_SEC
                                    )
                                    payloadBytes = empty
                                    payloadOff = 0
                                    payloadLen = empty.size
                                    shown = "-"
                                    tag = "poisoned->empty"
                                }
                            }
                        }
                        stats.realAnswers++
                        if (tag.startsWith("poisoned")) stats.poisonedAnswers++
                        log("dns-ans ${name ?: "?"} t=${type ?: "?"} -> $shown [$tag] via=$server")
                        writeTun(
                            IpPacket.buildUdp(
                                srcIp = replyAddr, dstIp = clientIp,
                                srcPort = 53, dstPort = clientPort,
                                payload = payloadBytes, payloadOff = payloadOff, payloadLen = payloadLen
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
                onFlows(flowCountRef.get())
                if (now - lastStatsAt >= STATS_MS) {
                    lastStatsAt = now
                    val hw = writeQueue.takeHighWater()
                    log(
                        "stats dns=${stats.dnsQueries} fake=${stats.fakeAnswers}" +
                            " real=${stats.realAnswers} poisoned=${stats.poisonedAnswers}" +
                            " sni=${stats.sniRecoveries} poison-fb=${stats.sinkholeFallbacks}" +
                            " direct-fail=${stats.directDialFailures} quic-block=${stats.quicBlocks}" +
                            " flows=${flowCountRef.get()} dnsMode=${snapshot.settings.dnsMode}" +
                            " txq=${writeQueue.depth()}/${WRITE_QUEUE} txqHighWtr=$hw" +
                            " txqFull=${writeQueue.fullEvents} retx=${stats.retransmits}" +
                            " retxCloses=${stats.retransmitCloses}" +
                            " budgetUsed=${flowBudget.usedBytes()}/${FLOW_BUDGET_BYTES}" +
                            " kbpsDown=${stats.bytesDown * 8 / (STATS_MS / 1000)}" +
                            " kbpsUp=${stats.bytesUp * 8 / (STATS_MS / 1000)}"
                    )
                    stats.retransmits = 0
                    stats.retransmitCloses = 0
                    stats.bytesDown = 0
                    stats.bytesUp = 0
                }
            }
        } catch (_: InterruptedException) {
        }
    }

    private fun bumpFlows(delta: Int) {
        onFlows(flowCountRef.addAndGet(delta).coerceAtLeast(0))
    }

    private fun closeQuietly(c: Closeable?) {
        try {
            c?.close()
        } catch (_: IOException) {
        }
    }
}
