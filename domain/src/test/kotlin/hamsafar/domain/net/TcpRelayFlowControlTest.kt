package hamsafar.domain.net

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

/**
 * v0.7.14 flow-control stress tests: a fast upstream, a slow TUN writer and a
 * stalling client must never lose bytes silently, never exceed the buffered
 * budget, and never close the flow with retransmit-limit (E1).
 */
class TcpRelayFlowControlTest {

    private class Collector : TcpRelay.Sink {
        val data = ArrayList<Byte>()
        var closed = false
        var reason: String? = null
        override fun write(data: ByteArray, off: Int, len: Int) {
            for (i in off until off + len) this.data.add(data[i])
        }
        override fun close() {
            closed = true
        }
        override fun closeReason(reason: String) {
            this.reason = reason
            closed = true
        }
    }

    private val flow = FlowKey(
        srcIp = "10.0.0.2", srcPort = 55555,
        dstIp = "93.184.216.34", dstPort = 443,
        protocol = IpPacket.PROTO_TCP
    )

    private fun clientAck(seq: Int, ackNum: Int, window: Int = 64240, windowScale: Int = -1): ByteArray {
        val opts = if (windowScale >= 0) byteArrayOf(1, 3, 3, windowScale.toByte(), 1, 1, 1, 1) else null
        return IpPacket.buildTcp(
            flow.srcIp, flow.dstIp, flow.srcPort, flow.dstPort,
            seq, ackNum, IpPacket.FLAG_ACK, window, ByteArray(0), options = opts
        )
    }

    private fun feedRelay(relay: TcpRelay, pkt: ByteArray, now: Long) {
        val parsed = IpPacket.parse(pkt, pkt.size)!!
        relay.onSegment(pkt, IpPacket.tcp(parsed)!!, now)
    }

    /** Simulated client: consumes packets in order and tracks sequence space. */
    private class Client(val isn: Int) {
        var expectedSeq: Int = isn + 1
        val received = ArrayList<Byte>()
        var gaps = 0
        var duplicates = 0

        fun consume(pkt: ByteArray) {
            val parsed = IpPacket.parse(pkt, pkt.size) ?: return
            val seg = IpPacket.tcp(parsed) ?: return
            if (seg.payloadLength <= 0) return
            val offset = seg.seq - expectedSeq
            if (offset == 0) {
                for (i in seg.payloadOffset until seg.payloadOffset + seg.payloadLength) received.add(pkt[i])
                expectedSeq += seg.payloadLength
            } else if (offset < 0) {
                duplicates++
                val skip = -offset
                if (skip < seg.payloadLength) {
                    for (i in seg.payloadOffset + skip until seg.payloadOffset + seg.payloadLength) received.add(pkt[i])
                    expectedSeq += seg.payloadLength - skip
                }
            } else {
                gaps++
            }
        }

        fun bytes(): ByteArray = ByteArray(received.size) { received[it] }
    }

    private fun deterministicBytes(n: Int): ByteArray = ByteArray(n) { (it * 31 + 7).toByte() }

    /**
     * Runs the engine's read loop against the relay: read upstream only while
     * [TcpRelay.writableSpace] allows, drain a few packets per step to the
     * client ("slow TUN"), client ACKs what it got, housekeeping each step.
     * Returns the virtual time at the end.
     */
    private fun drive(
        relay: TcpRelay,
        tunnel: ArrayDeque<ByteArray>,
        upstream: ByteArray,
        startPos: Int,
        expectedTotal: Int,
        client: Client,
        drainPerStep: Int,
        nowStart: Long,
        stepMs: Long = 50,
        onStep: (buffered: Int) -> Unit = {}
    ): Long {
        var now = nowStart
        var pos = startPos
        var iterations = 0
        while (iterations++ < 500_000) {
            while (pos < upstream.size) {
                val space = relay.writableSpace()
                if (space <= 0) break
                val n = minOf(space, upstream.size - pos, 16384)
                relay.onUpstreamData(upstream, pos, n, now)
                pos += n
            }
            if (pos >= upstream.size && tunnel.isEmpty() && client.received.size == expectedTotal) break
            if (relay.closed) break
            var drained = 0
            while (drained < drainPerStep && tunnel.isNotEmpty()) {
                client.consume(tunnel.removeFirst())
                drained++
            }
            if (drained > 0) feedRelay(relay, clientAck(4001, client.expectedSeq), now)
            relay.tick(now)
            onStep(relay.bufferedBytes())
            now += stepMs
        }
        return now
    }

    @Test
    fun severalMbThroughSlowTunCompletesWithoutLoss() {
        val total = 3 * 1024 * 1024
        val upstream = deterministicBytes(total)
        val queue = ArrayDeque<ByteArray>()
        val sink = Collector()
        val relay = TcpRelay(flow, clientIsn = 4000, initialSeq = 9000, mtu = 1400, sink = sink) { queue.offer(it) }
        val client = Client(9000)
        var maxBuffered = 0
        drive(
            relay = relay, tunnel = queue, upstream = upstream, startPos = 0,
            expectedTotal = total, client = client, drainPerStep = 4, nowStart = 1000,
            onStep = { b -> if (b > maxBuffered) maxBuffered = b }
        )
        assertArrayEquals(upstream, client.bytes())
        assertEquals(0, client.gaps)
        assertNull("flow closed by ${sink.reason}", sink.reason?.takeIf { it == "retransmit-limit" })
        assertTrue("buffered grew past the bound: $maxBuffered", maxBuffered <= TcpRelay.MAX_BUFFERED_BYTES)
        println("slow-tun 3MB: retransmits=${relay.retransmits} queueDrops=${relay.queueDrops} maxBuffered=$maxBuffered")
    }

    @Test
    fun clientStallFor10SecondsThenResumeStillCompletes() {
        val total = 512 * 1024
        val upstream = deterministicBytes(total)
        val queue = ArrayDeque<ByteArray>()
        val sink = Collector()
        val relay = TcpRelay(flow, clientIsn = 4000, initialSeq = 9000, mtu = 1400, sink = sink) { queue.offer(it) }
        val client = Client(9000)
        var now = 1000L
        feedRelay(relay, clientAck(4001, 9001), now)
        // Fill the send buffer and the client window; the TUN side is stalled.
        var pos = 0
        while (pos < upstream.size) {
            val space = relay.writableSpace()
            if (space <= 0) break
            val n = minOf(space, upstream.size - pos, 16384)
            relay.onUpstreamData(upstream, pos, n, now)
            pos += n
        }
        assertTrue("nothing buffered before the stall", relay.bufferedBytes() > 0 || queue.isNotEmpty())
        // 10 s of virtual time with no drains and no ACKs.
        repeat(10) {
            now += 1000
            relay.tick(now)
            assertTrue("relay closed during stall (${sink.reason})", !relay.closed)
        }
        // Resume: client drains the backlog and then the rest flows.
        drive(
            relay = relay, tunnel = queue, upstream = upstream, startPos = pos,
            expectedTotal = total, client = client, drainPerStep = 16, nowStart = now
        )
        assertArrayEquals(upstream, client.bytes())
        assertNull("flow closed by ${sink.reason}", sink.reason?.takeIf { it == "retransmit-limit" })
        println("stall-10s: retransmits=${relay.retransmits} queueDrops=${relay.queueDrops}")
    }

    @Test
    fun longLivedIdleThenBurstyFlowSurvives() {
        val queue = ArrayDeque<ByteArray>()
        val sink = Collector()
        val relay = TcpRelay(flow, clientIsn = 4000, initialSeq = 9000, mtu = 1400, sink = sink) { queue.offer(it) }
        val client = Client(9000)
        var now = 1000L
        feedRelay(relay, clientAck(4001, 9001), now)
        val first = deterministicBytes(1024)
        relay.onUpstreamData(first, 0, first.size, now)
        while (queue.isNotEmpty()) client.consume(queue.removeFirst())
        feedRelay(relay, clientAck(4001, client.expectedSeq), now)
        assertArrayEquals(first, client.bytes())

        // Idle for 60 s of virtual time (a quiet websocket); ticks only.
        repeat(60) {
            now += 1000
            relay.tick(now)
        }
        assertTrue("idle flow was closed (${sink.reason})", !relay.closed)

        val burst = deterministicBytes(256 * 1024)
        drive(
            relay = relay, tunnel = queue, upstream = burst, startPos = 0,
            expectedTotal = first.size + burst.size, client = client,
            drainPerStep = 16, nowStart = now
        )
        assertArrayEquals(first + burst, client.bytes())
        assertNull("flow closed by ${sink.reason}", sink.reason?.takeIf { it == "retransmit-limit" })
    }

    @Test
    fun windowScalingRaisesInflightAbove64Kb() {
        val queue = ArrayDeque<ByteArray>()
        val sink = Collector()
        val synOpts = byteArrayOf(1, 3, 3, 7, 1, 1, 1, 1) // NOP, WS=7, NOPs
        val relay = TcpRelay(
            flow, clientIsn = 4000, initialSeq = 9000, mtu = 1400, sink = sink,
            emit = { queue.offer(it) }, clientSynOptions = synOpts
        )
        val synAckPkt = queue.poll()!!
        val synAck = IpPacket.tcp(IpPacket.parse(synAckPkt, synAckPkt.size)!!)!!
        assertEquals("SYN-ACK must carry the window scale", 7, synAck.windowScale())
        assertEquals(TcpRelay.WINDOW shl 7, relay.advertisedWindow())

        feedRelay(relay, clientAck(4001, 9001, window = 64240, windowScale = 7), 1000)
        val data = deterministicBytes(256 * 1024)
        relay.onUpstreamData(data, 0, relay.writableSpace(), 1000)
        var inQueueBytes = 0
        for (p in queue) {
            val seg = IpPacket.tcp(IpPacket.parse(p, p.size)!!)!!
            inQueueBytes += seg.payloadLength
        }
        assertTrue(
            "only $inQueueBytes bytes in flight; window scaling not honored",
            inQueueBytes > 64 * 1024
        )
    }

    @Test
    fun noScaleWhenClientDidNotOfferIt() {
        val queue = ArrayDeque<ByteArray>()
        val sink = Collector()
        val relay = TcpRelay(flow, clientIsn = 4000, initialSeq = 9000, mtu = 1400, sink = sink) { queue.offer(it) }
        val synAckPkt = queue.poll()!!
        val synAck = IpPacket.tcp(IpPacket.parse(synAckPkt, synAckPkt.size)!!)!!
        assertNull("no WS option unless the client offered one", synAck.windowScale())
        assertEquals(TcpRelay.WINDOW, relay.advertisedWindow())
    }
}
