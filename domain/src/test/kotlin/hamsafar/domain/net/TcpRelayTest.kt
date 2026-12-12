package hamsafar.domain.net

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TcpRelayTest {

    private class Collector : TcpRelay.Sink {
        val data = ArrayList<Byte>()
        var closed = false
        override fun write(data: ByteArray, off: Int, len: Int) {
            for (i in off until off + len) this.data.add(data[i])
        }

        override fun close() {
            closed = true
        }

        fun bytes(): ByteArray = ByteArray(data.size) { data[it] }
    }

    private val flow = FlowKey(
        srcIp = "10.0.0.2", srcPort = 55555,
        dstIp = "93.184.216.34", dstPort = 443,
        protocol = IpPacket.PROTO_TCP
    )

    private fun clientPacket(seq: Int, ackNum: Int, flags: Int, payload: ByteArray = ByteArray(0), options: ByteArray? = null): ByteArray =
        IpPacket.buildTcp(flow.srcIp, flow.dstIp, flow.srcPort, flow.dstPort, seq, ackNum, flags, 65535, payload, options = options)

    @Test
    fun synAckAndDataFlow() {
        val emitted = ArrayList<ByteArray>()
        val sink = Collector()
        val relay = TcpRelay(flow, clientIsn = 4000, initialSeq = 9000, sink = sink) { emitted.add(it) }

        // construction emits SYN-ACK
        assertEquals(1, emitted.size)
        val synAck = IpPacket.parse(emitted[0], emitted[0].size)!!
        val t = IpPacket.tcp(synAck)!!
        assertTrue(t.syn && t.ack)
        assertEquals(4001, t.ackNum)
        assertEquals(9000, t.seq)

        // client ACK for the SYN-ACK
        val ackPkt = clientPacket(4001, 9001, IpPacket.FLAG_ACK)
        relay.onSegment(ackPkt, IpPacket.tcp(IpPacket.parse(ackPkt, ackPkt.size)!!)!!, 11)

        // client sends payload
        val payload = "GET / HTTP/1.0\r\n\r\n".toByteArray()
        val dataPkt = clientPacket(4001, 9001, IpPacket.FLAG_PSH or IpPacket.FLAG_ACK, payload)
        relay.onSegment(dataPkt, IpPacket.tcp(IpPacket.parse(dataPkt, dataPkt.size)!!)!!, 12)
        assertArrayEquals(payload, sink.bytes())

        // app ACK emitted back
        val last = emitted.last()
        val ackT = IpPacket.tcp(IpPacket.parse(last, last.size)!!)!!
        assertEquals(4001 + payload.size, ackT.ackNum)

        // upstream data → emitted toward app
        val before = emitted.size
        relay.onUpstreamData("HTTP/1.0 200 OK\r\n\r\n".toByteArray(), 0, 19, 13)
        assertEquals(before + 1, emitted.size)
        val up = IpPacket.parse(emitted.last(), emitted.last().size)!!
        val upTcp = IpPacket.tcp(up)!!
        assertEquals(19, upTcp.payloadLength)

        // client ACKs everything → unacked pruned, no retransmit on tick
        val ack2 = clientPacket(4001 + payload.size, 9001 + 20, IpPacket.FLAG_ACK)
        relay.onSegment(ack2, IpPacket.tcp(IpPacket.parse(ack2, ack2.size)!!)!!, 14)
        val n = emitted.size
        relay.tick(5000)
        assertEquals(n, emitted.size)
    }

    @Test
    fun retransmitOnTick() {
        val emitted = ArrayList<ByteArray>()
        val sink = Collector()
        val relay = TcpRelay(flow, clientIsn = 0, initialSeq = 0, sink = sink) { emitted.add(it) }
        relay.onUpstreamData(byteArrayOf(9, 9, 9), 0, 3, 100)
        assertEquals(2, emitted.size) // SYN-ACK + data
        relay.tick(100 + TcpRelay.RETRANSMIT_MS + 1)
        assertEquals(3, emitted.size) // retransmit
        assertArrayEquals(emitted[1], emitted[2])
    }

    @Test
    fun finFromClientClosesSink() {
        val emitted = ArrayList<ByteArray>()
        val sink = Collector()
        val relay = TcpRelay(flow, clientIsn = 100, initialSeq = 500, sink = sink) { emitted.add(it) }
        val fin = clientPacket(101, 501, IpPacket.FLAG_FIN or IpPacket.FLAG_ACK)
        relay.onSegment(fin, IpPacket.tcp(IpPacket.parse(fin, fin.size)!!)!!, 10)
        assertEquals(true, sink.closed)
    }

    @Test
    fun upstreamCloseSendsFin() {
        val emitted = ArrayList<ByteArray>()
        val sink = Collector()
        val relay = TcpRelay(flow, clientIsn = 100, initialSeq = 500, sink = sink) { emitted.add(it) }
        relay.onUpstreamClosed(10)
        val last = emitted.last()
        val t = IpPacket.tcp(IpPacket.parse(last, last.size)!!)!!
        assertTrue(t.fin)
        assertEquals(501, t.seq) // after SYN
    }

    @Test
    fun dataBeforeClientAckReachesSink() {
        // v0.7.13 relay-before-connect: SYN-ACK goes out at construction, so
        // an eager client may send payload without ACKing first. The relay
        // must buffer/forward it, not drop it for missing ACK state.
        val emitted = ArrayList<ByteArray>()
        val sink = Collector()
        val relay = TcpRelay(flow, clientIsn = 7000, initialSeq = 30000, sink = sink) { emitted.add(it) }
        val payload = byteArrayOf(0x16, 0x03, 0x01, 0x01)
        // PSH+ACK with ackNum still expecting SYN-ACK+1 = 30001, no prior ACK packet.
        val pkt = clientPacket(7001, 30001, IpPacket.FLAG_PSH or IpPacket.FLAG_ACK, payload)
        relay.onSegment(pkt, IpPacket.tcp(IpPacket.parse(pkt, pkt.size)!!)!!, 30000)
        assertArrayEquals(payload, sink.bytes())

        // Upstream data arriving before any client ACK is still delivered.
        val before = emitted.size
        relay.onUpstreamData(byteArrayOf(0x16, 0x03, 0x03), 0, 3, 30001)
        assertEquals(before + 1, emitted.size)
    }
}
