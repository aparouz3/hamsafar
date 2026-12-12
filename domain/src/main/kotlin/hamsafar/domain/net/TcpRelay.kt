package hamsafar.domain.net

import kotlin.random.Random

/**
 * One TUN-side TCP connection terminated in userspace.
 *
 * The relay owns sequence numbers toward the local app: the upstream proxy
 * socket is a plain byte stream, so onSYN has already been answered by the
 * dialer and this class emits the SYN-ACK as soon as it is constructed.
 *
 * Flow control (v0.7.14):
 *  - upstream bytes are queued in a bounded per-flow send buffer, additionally
 *    gated by a shared [FlowBudget]; callers must ask [writableSpace] before
 *    reading from the upstream socket, which is the backpressure that stops a
 *    fast download from overflowing the TUN write queue,
 *  - segments are only sent while they fit in the client's advertised window
 *    (scaled per RFC 7323 when the client offered a window scale),
 *  - [emit] returning false means "queue full": the segment stays queued and
 *    is retried, and the drop is not counted against the retransmit limit,
 *  - retransmission uses an RFC 6298 style RTO with exponential backoff, a
 *    time deadline instead of a small retry count, and triple-duplicate-ACK
 *    fast retransmit.
 *
 * Not thread-safe: the engine funnels all calls for one flow through a
 * single lock.
 */
class TcpRelay(
    private val flow: FlowKey,
    clientIsn: Int,
    initialSeq: Int = Random.nextInt(),
    private val mtu: Int = 1400,
    private val sink: Sink,
    private val budget: FlowBudget? = null,
    private val maxBuffered: Int = MAX_BUFFERED_BYTES,
    /**
     * The client's SYN options (relay-before-connect: the engine answers the
     * SYN itself, so the handshake must carry the client's window scale now,
     * not after the fact).
     */
    clientSynOptions: ByteArray? = null,
    /** Returns false when the TUN write queue is full (backpressure). */
    private val emit: (ByteArray) -> Boolean
) {
    interface Sink {
        fun write(data: ByteArray, off: Int, len: Int)
        fun close()
        /** Same as [close] but records why the flow ended, for logging. */
        fun closeReason(reason: String) {
            close()
        }
    }

    enum class State { ESTABLISHED, FIN_SENT, CLOSED }

    var state: State = State.ESTABLISHED
        private set

    private var mySeq: Int = initialSeq
    private val synSeq: Int = initialSeq
    private var clientNext: Int = clientIsn + 1
    private var sentFin: Boolean = false
    private var clientFin: Boolean = false
    private var lastActiveMs: Long = System.currentTimeMillis()

    /** Highest sequence number the client has acknowledged. */
    private var sndUna: Int = initialSeq
    /** Client's advertised receive window, already scaled. */
    private var clientWindow: Int = WINDOW
    /** Window-scale shift offered by the client's SYN; 0 when absent. */
    private var peerWndScale: Int = 0
    /** True once the client's SYN carried a WF option. */
    private var peerSentScale: Boolean = IpPacket.Tcp.windowScaleOf(clientSynOptions ?: ByteArray(0))
        ?.let { v -> peerWndScale = v; true } ?: false

    /** Data read from upstream and not yet emitted. */
    private class Chunk(val data: ByteArray)
    private val sendQueue = ArrayDeque<Chunk>()

    private class Sent(
        val seq: Int,
        val packet: ByteArray,
        val payloadLen: Int,
        var firstSentMs: Long,
        var lastSentMs: Long,
        var retries: Int = 0
    )

    private val unacked = ArrayDeque<Sent>()

    /** Diagnostics for the flow-close log line. */
    var retransmits: Long = 0L
        private set
    var queueDrops: Long = 0L
        private set
    var bytesBuffered: Int = 0
        private set

    private var dupAcks: Int = 0

    init {
        emit(build(synSeq, clientNext, IpPacket.FLAG_SYN or IpPacket.FLAG_ACK, ByteArray(0), 0, 0, synOptions()))
        mySeq += 1
    }

    val closed: Boolean get() = state == State.CLOSED

    /** Receive window in bytes that we advertise to the client. */
    fun advertisedWindow(): Int =
        if (peerSentScale) WINDOW shl WS_SHIFT else WINDOW

    /** The 16-bit window field we put in headers. */
    fun advertisedWindowField(): Int = WINDOW

    /** Window-scale shift we advertised in our SYN-ACK, null if none. */
    fun windowScaleOut(): Int? = if (peerSentScale) WS_SHIFT else null

    /** Returns all buffered/queued bytes to the shared budget (engine teardown). */
    fun discardBuffer() {
        releaseBuffer()
    }

    /**
     * How many upstream bytes this flow may accept right now. The engine
     * reads only this many bytes from the upstream socket, so a slow TUN
     * drains the socket slowly and the server's TCP window closes.
     */
    fun writableSpace(): Int {
        if (state == State.CLOSED) return 0
        val perFlow = (maxBuffered - bytesBuffered).coerceAtLeast(0)
        val shared = budget?.available() ?: Int.MAX_VALUE
        return minOf(perFlow, shared)
    }

    /** Bytes read from upstream but not yet acknowledged by the client. */
    fun bufferedBytes(): Int = bytesBuffered

    /** Feeds one client packet into the relay. [payload] aliases [buf]. */
    fun onSegment(
        buf: ByteArray,
        seg: IpPacket.Tcp,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (state == State.CLOSED) {
            if (!seg.rst) emitRst(seg.seq, seg.fin || seg.payloadLength > 0)
            return
        }
        lastActiveMs = nowMs

        if (seg.rst) {
            closeInternal("client-rst")
            return
        }

        // Window scaling is negotiated at construction (clientSynOptions):
        // a SYN seen here is a retransmission, and our SYN-ACK already went
        // out, so a scale option arriving now must be ignored (RFC 7323 §2.2).
        clientWindow = (seg.window.toLong() shl peerWndScale).coerceAtMost(MAX_WINDOW.toLong()).toInt()

        if (seg.ack) {
            val ackedBefore = sndUna
            pruneUnacked(seg.ackNum, nowMs)
            val progressed = (seg.ackNum - sndUna) > 0
            if (progressed) {
                sndUna = seg.ackNum
                dupAcks = 0
            } else if (seg.payloadLength == 0 && !seg.syn && !seg.fin &&
                seg.ackNum == sndUna && unacked.isNotEmpty() && ackedBefore == sndUna
            ) {
                // Duplicate ACK: three of them mean a segment was lost.
                dupAcks++
                if (dupAcks == 3) {
                    val head = unacked.firstOrNull()
                    if (head != null && emit(head.packet)) {
                        head.lastSentMs = nowMs
                        head.retries++
                        retransmits++
                        dupAcks = 0
                    }
                }
            }
            flush(nowMs)
        }

        if (seg.syn && seg.seq == clientNext - 1) {
            // Retransmitted SYN: resend our SYN-ACK verbatim.
            emit(build(synSeq, clientNext, IpPacket.FLAG_SYN or IpPacket.FLAG_ACK, ByteArray(0), 0, 0, synOptions()))
            return
        }

        var needAck = false
        if (seg.payloadLength > 0) {
            if (seg.seq == clientNext) {
                clientNext += seg.payloadLength
                sink.write(buf, seg.payloadOffset, seg.payloadLength)
                needAck = true
            } else if (seg.seq - clientNext < 0) {
                // Retransmit of already-forwarded bytes: just re-ACK.
                needAck = true
            } else {
                // Out-of-order: drop payload (sender retransmits), re-ACK expected.
                needAck = true
            }
        }

        if (seg.fin) {
            if (seg.seq + seg.payloadLength == clientNext) {
                clientNext += 1
                clientFin = true
                sink.closeReason("client-fin")
                needAck = true
                if (!sentFin) maybeSendFin(nowMs)
            } else {
                needAck = true
            }
        }

        if (needAck) emitAck()
    }

    /**
     * Bytes read from the upstream socket. They are copied into the bounded
     * send buffer and emitted as far as the client window allows; the caller
     * must not pass more than [writableSpace] returned just before the read.
     */
    fun onUpstreamData(data: ByteArray, off: Int, len: Int, nowMs: Long = System.currentTimeMillis()) {
        if (state == State.CLOSED || len <= 0) return
        lastActiveMs = nowMs
        val accept = minOf(len, writableSpace())
        if (accept <= 0) {
            queueDrops++
            return
        }
        budget?.tryReserve(accept)
        sendQueue.addLast(Chunk(data.copyOfRange(off, off + accept)))
        bytesBuffered += accept
        flush(nowMs)
    }

    /** Upstream socket hit EOF: tell the client the server is done sending. */
    fun onUpstreamClosed(nowMs: Long = System.currentTimeMillis()) {
        if (state == State.CLOSED) return
        lastActiveMs = nowMs
        upstreamEof = true
        flush(nowMs)
        if (sendQueue.isEmpty() && !sentFin) maybeSendFin(nowMs)
    }

    private var upstreamEof = false

    /** Periodic housekeeping: retransmit stale segments, reap idle flows. */
    fun tick(nowMs: Long) {
        if (state == State.CLOSED) return
        val it = unacked.iterator()
        while (it.hasNext()) {
            val s = it.next()
            val rto = rtoFor(s.retries)
            if (nowMs - s.lastSentMs < rto) continue
            if (nowMs - s.firstSentMs >= RETRANSMIT_DEADLINE_MS) {
                // A real stall: the client stopped acknowledging for minutes.
                emitRst(mySeq, false)
                closeInternal("retransmit-limit")
                return
            }
            if (emit(s.packet)) {
                s.lastSentMs = nowMs
                s.retries++
                retransmits++
            } else {
                // Our own queue is full: do not count this against the flow.
                queueDrops++
            }
        }
        flush(nowMs)
        if (nowMs - lastActiveMs > IDLE_TIMEOUT_MS) {
            emitRst(mySeq, false)
            closeInternal("timeout")
        }
    }

    /** Sends queued chunks while the client window has room. */
    private fun flush(nowMs: Long) {
        if (state == State.CLOSED) return
        val maxPayload = mtu - IpPacket.HEADER_LEN - IpPacket.TCP_HEADER_LEN
        while (sendQueue.isNotEmpty()) {
            val limit = minOf(clientWindow, MAX_INFLIGHT_BYTES)
            val inflight = mySeq - sndUna
            if (inflight >= limit) return
            val chunk = sendQueue.first()
            val allowed = minOf(chunk.data.size, limit - inflight, maxPayload)
            if (allowed <= 0) return
            val payload = if (allowed == chunk.data.size) chunk.data else chunk.data.copyOfRange(0, allowed)
            val packet = build(mySeq, clientNext, IpPacket.FLAG_ACK or IpPacket.FLAG_PSH, payload, 0, payload.size)
            if (!emit(packet)) {
                queueDrops++
                return
            }
            if (allowed == chunk.data.size) {
                sendQueue.removeFirst()
            } else {
                sendQueue.removeFirst()
                sendQueue.addFirst(Chunk(chunk.data.copyOfRange(allowed, chunk.data.size)))
            }
            bytesBuffered -= allowed
            unacked.addLast(Sent(mySeq, packet, payload.size, nowMs, nowMs))
            mySeq += allowed
        }
        if (upstreamEof && sendQueue.isEmpty() && !sentFin) maybeSendFin(nowMs)
    }

    private fun rtoFor(retries: Int): Long {
        var rto = RTO_INITIAL_MS
        repeat(retries.coerceAtMost(6)) { rto = minOf(rto * 2, RTO_MAX_MS) }
        return rto
    }

    private fun pruneUnacked(ackNum: Int, nowMs: Long) {
        // Drop segments fully covered by the cumulative ack.
        val it = unacked.iterator()
        while (it.hasNext()) {
            val s = it.next()
            val end = s.seq + s.payloadLen
            if (ackNum - s.seq >= 0 && ackNum - end >= 0) {
                budget?.release(s.payloadLen)
                it.remove()
            } else {
                break
            }
        }
        lastActiveMs = nowMs
    }

    private fun maybeSendFin(nowMs: Long) {
        if (sentFin) return
        sentFin = true
        val packet = build(mySeq, clientNext, IpPacket.FLAG_FIN or IpPacket.FLAG_ACK, ByteArray(0), 0, 0)
        emit(packet)
        unacked.addLast(Sent(mySeq, packet, 1, nowMs, nowMs))
        mySeq += 1
        state = State.FIN_SENT
        if (clientFin) {
            // Both sides closed their sending direction; drop once the
            // client's ACK for our FIN lands (pruneUnacked area) or on tick.
            // We simply mark closed after sending FIN + client FIN seen:
            // the kernel will RST a stray retransmit cleanly.
            state = State.CLOSED
            releaseBuffer()
            sink.closeReason("upstream-fin")
        }
    }

    private fun closeInternal(reason: String) {
        if (state == State.CLOSED) return
        state = State.CLOSED
        releaseBuffer()
        sink.closeReason(reason)
    }

    /** Returns every buffered/queued byte to the shared budget exactly once. */
    private fun releaseBuffer() {
        if (bytesBuffered > 0) {
            budget?.release(bytesBuffered)
            bytesBuffered = 0
        }
        sendQueue.clear()
        for (s in unacked) budget?.release(s.payloadLen)
        unacked.clear()
    }

    private fun emitAck() {
        emit(build(mySeq, clientNext, IpPacket.FLAG_ACK, ByteArray(0), 0, 0))
    }

    private fun emitRst(seq: Int, ackFin: Boolean) {
        emit(
            IpPacket.buildRst(
                srcIp = flow.dstIp,
                dstIp = flow.srcIp,
                srcPort = flow.dstPort,
                dstPort = flow.srcPort,
                seq = seq,
                ackNum = clientNext
            )
        )
    }

    private fun build(
        seq: Int,
        ackNum: Int,
        flags: Int,
        payload: ByteArray,
        off: Int,
        len: Int,
        options: ByteArray? = null
    ): ByteArray =
        IpPacket.buildTcp(
            srcIp = flow.dstIp,
            dstIp = flow.srcIp,
            srcPort = flow.dstPort,
            dstPort = flow.srcPort,
            seq = seq,
            ackNum = ackNum,
            flags = flags,
            window = WINDOW,
            payload = payload,
            payloadOff = off,
            payloadLen = len,
            options = options
        )

    /**
     * SYN-ACK options. We advertise a window scale only when the client
     * offered one (RFC 7323 forbids scaling a window whose peer did not
     * negotiate it), so bulk downloads can use a receive window above 64 KB.
     */
    private fun synOptions(): ByteArray? {
        if (!peerSentScale) return null
        // Ws option padded to 4 bytes: NOP + WS(kind=3,len=3) + NOP
        return byteArrayOf(1, 3, 3, WS_SHIFT.toByte(), 1, 1, 1, 1)
    }

    companion object {
        /** Advertised window field; the scale option turns it into bytes. */
        const val WINDOW = 64240
        /** Shift advertised in the SYN-ACK when the client offered WF. */
        const val WS_SHIFT = 7
        /** Absolute cap on the client's (scaled) advertised window. */
        const val MAX_WINDOW = 8 * 1024 * 1024
        /** Never put more than this in flight regardless of the window. */
        const val MAX_INFLIGHT_BYTES = 512 * 1024
        /** Per-flow send buffer bound (also clamped by the FlowBudget). */
        const val MAX_BUFFERED_BYTES = 256 * 1024
        /** RFC 6298 initial RTO; doubles per retry up to [RTO_MAX_MS]. */
        const val RTO_INITIAL_MS = 1000L
        const val RTO_MAX_MS = 30_000L
        /** A flow is only killed when the client has not acked for this long. */
        const val RETRANSMIT_DEADLINE_MS = 120_000L
        /** Kept for the existing log/tests; the RTO now starts here. */
        const val RETRANSMIT_MS = RTO_INITIAL_MS
        const val MAX_RETRIES = 5
        const val IDLE_TIMEOUT_MS = 300_000L
    }
}
