package hamsafar.domain.net

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IpPacketTest {

    @Test
    fun buildTcpRoundTrips() {
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val pkt = IpPacket.buildTcp(
            srcIp = "10.0.0.2", dstIp = "93.184.216.34",
            srcPort = 51111, dstPort = 443,
            seq = 1000, ackNum = 2000,
            flags = IpPacket.FLAG_PSH or IpPacket.FLAG_ACK,
            window = 65535,
            payload = payload
        )
        val parsed = IpPacket.parse(pkt, pkt.size)
        assertNotNull(parsed)
        assertEquals("10.0.0.2", parsed!!.srcIp)
        assertEquals("93.184.216.34", parsed.dstIp)
        assertEquals(IpPacket.PROTO_TCP, parsed.protocol)
        val tcp = IpPacket.tcp(parsed)
        assertNotNull(tcp)
        assertEquals(51111, tcp!!.srcPort)
        assertEquals(443, tcp.dstPort)
        assertEquals(1000, tcp.seq)
        assertEquals(2000, tcp.ackNum)
        assertTrue(tcp.ack)
        assertArrayEquals(payload, pkt.copyOfRange(tcp.payloadOffset, tcp.payloadOffset + tcp.payloadLength))
        // checksum verifies: recomputing transport checksum yields 0
        val pseudo = pseudoChecksum(pkt, parsed)
        assertEquals(0, pseudo)
    }

    @Test
    fun buildUdpRoundTrips() {
        val payload = "hello".toByteArray()
        val pkt = IpPacket.buildUdp("10.10.0.1", "1.1.1.1", 53, 9, payload)
        val parsed = IpPacket.parse(pkt, pkt.size)!!
        val udp = IpPacket.udp(parsed)
        assertNotNull(udp)
        assertEquals(53, udp!!.srcPort)
        assertEquals(9, udp.dstPort)
        assertEquals(0, pseudoChecksum(pkt, parsed))
        assertArrayEquals(payload, pkt.copyOfRange(udp.payloadOffset, udp.payloadOffset + udp.payloadLength))
    }

    @Test
    fun headerChecksumVerifies() {
        val pkt = IpPacket.buildTcp("10.0.0.2", "8.8.8.8", 1, 2, 0, 0, IpPacket.FLAG_SYN, 8192)
        assertEquals(0, IpPacket.checksum(pkt, 0, IpPacket.HEADER_LEN))
    }

    @Test
    fun garbageRejected() {
        assertNull(IpPacket.parse(byteArrayOf(0x45, 0, 0), 3))
        assertNull(IpPacket.parse(ByteArray(20), 20)) // version 0
        val pkt = IpPacket.buildTcp("10.0.0.1", "10.0.0.2", 1, 2, 0, 0, IpPacket.FLAG_SYN, 1)
        // fragmented: set fragment offset
        pkt[7] = 1
        assertNull(IpPacket.parse(pkt, pkt.size))
    }

    @Test
    fun truncatedBufferRejected() {
        val pkt = IpPacket.buildTcp("10.0.0.1", "10.0.0.2", 1, 2, 0, 0, IpPacket.FLAG_SYN, 1)
        assertNull(IpPacket.parse(pkt, pkt.size - 1))
    }

    private fun pseudoChecksum(pkt: ByteArray, parsed: IpPacket.Parsed): Int {
        // recompute with checksum field included: must fold to 0
        val kind = if (parsed.protocol == IpPacket.PROTO_TCP) IpPacket.PROTO_TCP else IpPacket.PROTO_UDP
        val len = parsed.payloadLength
        var initial = 0L
        for (b in IpPacket.ipv4Bytes(parsed.srcIp)) initial += b.toInt() and 0xFF
        for (b in IpPacket.ipv4Bytes(parsed.dstIp)) initial += b.toInt() and 0xFF
        initial += kind.toLong()
        initial += len.toLong()
        return IpPacket.checksum(pkt, parsed.payloadOffset, len, initial)
    }
}
