package hamsafar.engine

import hamsafar.domain.net.DnsCodec
import hamsafar.domain.net.IpPacket
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Engine against an in-memory device: SYN handshake to a loopback echo
 * server, UDP echo, fake-DNS answers, slow-device backpressure, and the
 * flow-close log lines that carry the reason a flow died.
 */
class TunnelEngineDeviceTest : EngineTestBase() {

    @After
    fun tearDown() = stopEngine()

    @Test
    fun synToLoopbackEchoRelaysData() {
        val server = startTcpEcho()
        try {
            val dstPort = server.localPort
            val clientSeq = 1000

            // SYN
            device.inject(
                IpPacket.buildTcp(
                    srcIp = CLIENT_IP, dstIp = "127.0.0.1",
                    srcPort = CLIENT_PORT, dstPort = dstPort,
                    seq = clientSeq, ackNum = 0,
                    flags = IpPacket.FLAG_SYN, window = 65535
                )
            )
            val synAck = device.awaitPacket { p ->
                val t = tcpOf(p)
                t != null && t.syn && t.ack && t.dstPort == CLIENT_PORT
            }
            assertNotNull("no SYN-ACK back from engine:\n${dumpLog()}", synAck)
            val serverSeq = tcpOf(synAck!!)!!.seq

            // ACK (plain handshake completion)
            device.inject(
                IpPacket.buildTcp(
                    srcIp = CLIENT_IP, dstIp = "127.0.0.1",
                    srcPort = CLIENT_PORT, dstPort = dstPort,
                    seq = clientSeq + 1, ackNum = serverSeq + 1,
                    flags = IpPacket.FLAG_ACK, window = 65535
                )
            )
            // Data, same segment style a browser would use after the handshake.
            val payload = "hello engine".toByteArray(Charsets.US_ASCII)
            device.inject(
                IpPacket.buildTcp(
                    srcIp = CLIENT_IP, dstIp = "127.0.0.1",
                    srcPort = CLIENT_PORT, dstPort = dstPort,
                    seq = clientSeq + 1, ackNum = serverSeq + 1,
                    flags = IpPacket.FLAG_ACK or IpPacket.FLAG_PSH, window = 65535,
                    payload = payload
                )
            )
            val echo = device.awaitPacket(timeoutMs = 8_000) { p ->
                tcpPayloadOrNull(p)?.contentEquals(payload) == true
            }
            assertNotNull(
                "echoed payload never arrived back:\n${dumpLog()}",
                echo
            )
            assertTrue(awaitLog("flow-close", 8_000).not())
        } finally {
            server.close()
        }
    }

    @Test
    fun udpEchoThroughEngine() {
        val echo = startUdpEcho()
        try {
            val payload = "udp-ping".toByteArray(Charsets.US_ASCII)
            device.inject(
                IpPacket.buildUdp(
                    srcIp = CLIENT_IP, dstIp = "127.0.0.1",
                    srcPort = CLIENT_PORT, dstPort = echo.localPort,
                    payload = payload
                )
            )
            val reply = device.awaitPacket(timeoutMs = 8_000) { p ->
                val u = udpOf(p)
                u != null && u.dstPort == CLIENT_PORT
            }
            assertNotNull("no UDP reply:\n${dumpLog()}", reply)
            val u = udpOf(reply!!)!!
            val parsed = IpPacket.parse(reply, reply.size)!!
            val got = reply.copyOfRange(u.payloadOffset, u.payloadOffset + u.payloadLength)
            assertTrue(parsed.srcIp == "127.0.0.1")
            assertTrue(got.contentEquals(payload))
        } finally {
            echo.close()
        }
    }

    @Test
    fun dnsQueryGetsFakeIpAnswer() {
        device.inject(
            IpPacket.buildUdp(
                srcIp = CLIENT_IP, dstIp = FAKE_DNS,
                srcPort = 53_000, dstPort = 53,
                payload = dnsQuery("example.com")
            )
        )
        val reply = device.awaitPacket(timeoutMs = 5_000) { p ->
            val u = udpOf(p)
            u != null && u.srcPort == 53 && u.dstPort == 53_000
        }
        assertNotNull("no DNS reply:\n${dumpLog()}", reply)
        val u = udpOf(reply!!)!!
        val payload = reply.copyOfRange(u.payloadOffset, u.payloadOffset + u.payloadLength)
        val ips = DnsCodec.parseIps(payload, payload.size)
        assertEquals(1, ips.size)
        assertTrue("expected fake pool IP, got ${ips[0]}", ips[0].startsWith("198.18."))
    }

    @Test
    fun slowDeviceKeepsEngineAlive() {
        device.readDelayMs = 50
        val echo = startUdpEcho()
        try {
            repeat(20) { i ->
                device.inject(
                    IpPacket.buildUdp(
                        srcIp = CLIENT_IP, dstIp = "127.0.0.1",
                        srcPort = CLIENT_PORT, dstPort = echo.localPort,
                        payload = "p$i".toByteArray(Charsets.US_ASCII)
                    )
                )
            }
            // With a slow read side the engine must still process the queue;
            // no fatal log line may appear and protection must be engaged.
            Thread.sleep(3_000)
            assertTrue(
                "fatal engine error:\n${dumpLog()}",
                !hasLog("read loop died") && !hasLog("tun read loop died")
            )
        } finally {
            echo.close()
        }
    }

    @Test
    fun deadUpstreamLogsFlowCloseReason() {
        // 127.0.0.1:1 refuses instantly; the engine must report the flow-close line.
        val deadPort = 1
        device.inject(
            IpPacket.buildTcp(
                srcIp = CLIENT_IP, dstIp = "127.0.0.1",
                srcPort = CLIENT_PORT, dstPort = deadPort,
                seq = 5000, ackNum = 0,
                flags = IpPacket.FLAG_SYN, window = 65535
            )
        )
        val ok = awaitLog("flow-close", 10_000)
        assertTrue("no flow-close logged:\n${dumpLog()}", ok)
        assertTrue(
            "flow-close line should carry a reason:\n${dumpLog()}",
            synchronized(logLines) { logLines.any { it.contains("flow-close") && it.contains("reason=") } }
        )
    }

    private fun tcpPayloadOrNull(packet: ByteArray): ByteArray? = try {
        tcpPayload(packet).takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }
}
