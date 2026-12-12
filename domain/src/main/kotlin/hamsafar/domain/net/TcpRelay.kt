package hamsafar.domain.net

import kotlin.random.Random

/**
 * One TUN-side TCP connection terminated in userspace.
 *
 * The relay owns sequence numbers toward the local app: the upstream proxy
 * socket is a plain byte stream, so onSYN has already been answered by the
 * dialer and this class emits the SYN-ACK as soon as it is constructed.
 * Client segments go to [sink]; upstream socket reads come back through
 * [onUpstreamData] and are re-segmented at MTU boundaries.
 *
 * Not thread-safe: the engine funnels all calls for one flow through a
 * single lock. Retransmission is deliberately simple — every unacked
 * segment is resent verbatim once a second, up to five times, then the
 * connection is reset. That is enough for a LAN-side TUN.
 */
class TcpRelay(
    private val flow: FlowKey,
    clientIsn: Int,
    initialSeq: Int = Random.nextInt(),
    private val mtu: Int = 1400,
    private val sink: Sink,
    private val emit: (ByteArray) -> Unit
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

    private class Sent(val seq: Int, val packet: ByteArray, var sentAtMs: Long, var retries: Int = 0)

    private val unacked = ArrayDeque<Sent>()

    init {
        emit(build(synSeq, clientNext, IpPacket.FLAG_SYN or IpPacket.FLAG_ACK, ByteArray(0), 0, 0))
        mySeq += 1
    }

    val closed: Boolean get() = state == State.CLOSED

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

        if (seg.ack) pruneUnacked(seg.ackNum, nowMs)

        if (seg.syn && seg.seq == clientNext - 1) {
            // Retransmitted SYN: resend our SYN-ACK verbatim.
            emit(build(synSeq, clientNext, IpPacket.FLAG_SYN or IpPacket.FLAG_ACK, ByteArray(0), 0, 0))
            return
        }

        var needAck = false
        if (seg.payloadLength > 0) {
            if (seg.seq == clientNext) {
                clientNext += seg.payloadLength
                sink.write(buf, seg.payloadOffset, seg.payloadLength)
                needAck = true
            } else if (seg.seq < clientNext) {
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
                if (!sentFin) maybeSendFin()
            } else {
                needAck = true
            }
        }

        if (needAck) emitAck()
    }

    /** Bytes read from the upstream socket; re-segmented and emitted. */
    fun onUpstreamData(data: ByteArray, off: Int, len: Int, nowMs: Long = System.currentTimeMillis()) {
        if (state == State.CLOSED) return
        lastActiveMs = nowMs
        val maxPayload = (mtu - IpPacket.HEADER_LEN - IpPacket.TCP_HEADER_LEN).coerceAtLeast(1)
        var p = off
        val end = off + len
        while (p < end) {
            val chunk = minOf(maxPayload, end - p)
            val packet = emitData(mySeq, IpPacket.FLAG_ACK or IpPacket.FLAG_PSH, data, p, chunk)
            unacked.addLast(Sent(mySeq, packet, nowMs))
            mySeq += chunk
            p += chunk
        }
    }

    /** Upstream socket hit EOF: tell the client the server is done sending. */
    fun onUpstreamClosed(nowMs: Long = System.currentTimeMillis()) {
        if (state == State.CLOSED) return
        lastActiveMs = nowMs
        if (!sentFin) maybeSendFin()
    }

    /** Periodic housekeeping: retransmit stale segments, reap idle flows. */
    fun tick(nowMs: Long) {
        if (state == State.CLOSED) return
        val it = unacked.iterator()
        while (it.hasNext()) {
            val s = it.next()
            if (nowMs - s.sentAtMs >= RETRANSMIT_MS) {
                if (s.retries >= MAX_RETRIES) {
                    emitRst(mySeq, false)
                    closeInternal("retransmit-limit")
                    return
                }
                emit(s.packet)
                s.sentAtMs = nowMs
                s.retries++
            }
        }
        if (nowMs - lastActiveMs > IDLE_TIMEOUT_MS) {
            emitRst(mySeq, false)
            closeInternal("timeout")
        }
    }

    private fun pruneUnacked(ackNum: Int, nowMs: Long) {
        // Drop segments fully covered by the cumulative ack.
        val it = unacked.iterator()
        while (it.hasNext()) {
            val s = it.next()
            val end = s.seq + (s.packet.size - IpPacket.HEADER_LEN - IpPacket.TCP_HEADER_LEN)
            if (ackNum - s.seq >= 0 && ackNum - end >= 0) it.remove() else break
        }
        lastActiveMs = nowMs
    }

    private fun maybeSendFin() {
        if (sentFin) return
        sentFin = true
        val packet = emitData(mySeq, IpPacket.FLAG_FIN or IpPacket.FLAG_ACK, ByteArray(0), 0, 0)
        emit(packet)
        mySeq += 1
        state = State.FIN_SENT
        if (clientFin) {
            // Both sides closed their sending direction; drop once the
            // client's ACK for our FIN lands (pruneUnacked area) or on tick.
            // We simply mark closed after sending FIN + client FIN seen:
            // the kernel will RST a stray retransmit cleanly.
            state = State.CLOSED
            sink.closeReason("upstream-fin")
        }
    }

    private fun closeInternal(reason: String) {
        if (state == State.CLOSED) return
        state = State.CLOSED
        sink.closeReason(reason)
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

    private fun emitData(seq: Int, flags: Int, payload: ByteArray, off: Int, len: Int): ByteArray {
        val packet = build(seq, clientNext, flags, payload, off, len)
        emit(packet)
        return packet
    }

    private fun build(seq: Int, ackNum: Int, flags: Int, payload: ByteArray, off: Int, len: Int): ByteArray =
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
            payloadLen = len
        )

    companion object {
        const val WINDOW = 65535
        const val RETRANSMIT_MS = 1000L
        const val MAX_RETRIES = 5
        const val IDLE_TIMEOUT_MS = 300_000L
    }
}
