package hamsafar.engine

import hamsafar.domain.AppSettings
import hamsafar.domain.FakeDns
import hamsafar.domain.FlowInfo
import hamsafar.domain.net.DnsCodec
import hamsafar.domain.net.HostResolver
import hamsafar.domain.net.IpPacket
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Base for engine tests: runs [TunnelEngine] against an [InMemoryPacketDevice]
 * with a DIRECT-everything snapshot, a no-op resolver (every test address is
 * a literal) and a recording log.
 */
abstract class EngineTestBase {

    protected val device = InMemoryPacketDevice()
    protected val fakeDns = FakeDns()
    protected val logLines: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Every protect call must succeed; tests fail loudly otherwise. */
    protected val protectCalls = AtomicInteger()
    protected val protectFailures = AtomicInteger()

    private val protector = object : SocketProtector {
        override fun protect(socket: Socket): Boolean {
            protectCalls.incrementAndGet()
            val ok = true
            if (!ok) protectFailures.incrementAndGet()
            return ok
        }

        override fun protect(datagram: DatagramSocket): Boolean {
            protectCalls.incrementAndGet()
            val ok = true
            if (!ok) protectFailures.incrementAndGet()
            return ok
        }
    }

    private val ownerResolver = object : FlowOwnerResolver {
        override fun resolve(
            protocol: FlowInfo.Protocol,
            srcIp: String,
            srcPort: Int,
            dstIp: String,
            dstPort: Int
        ): FlowOwner = FlowOwner(uid = 10001, appId = "exe.test")
    }

    private val resolver = HostResolver(
        servers = emptyList(),
        protect = { true },
        timeoutMs = 300,
        systemResolve = { host -> listOf(host) }
    )

    protected val engine: TunnelEngine = TunnelEngine(
        device = device,
        fakeDns = fakeDns,
        ownerResolver = ownerResolver,
        protector = protector,
        fakeDnsAddress = FAKE_DNS,
        upstreamDns = listOf("127.0.0.1"),
        resolver = resolver,
        log = { msg -> logLines.add(msg) }
    ).also {
        it.updateSnapshot(RoutingSnapshot.empty(AppSettings(), ownAddresses = setOf(TUN_IP, FAKE_DNS)))
        it.start()
    }

    protected fun stopEngine() {
        engine.stop()
        device.close()
    }

    protected fun hasLog(fragment: String): Boolean = synchronized(logLines) {
        logLines.any { it.contains(fragment) }
    }

    protected fun awaitLog(fragment: String, timeoutMs: Long = 5_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (hasLog(fragment)) return true
            Thread.sleep(25)
        }
        return hasLog(fragment)
    }

    protected fun dumpLog(): String = synchronized(logLines) { logLines.joinToString("\n") }

    // ------------------------------------------------------------ fixtures

    /** TCP echo server on loopback; returns its port. */
    protected fun startTcpEcho(): ServerSocket {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true, name = "echo-tcp") {
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                thread(isDaemon = true, name = "echo-tcp-conn") {
                    client.use {
                        val input: InputStream = it.getInputStream()
                        val output: OutputStream = it.getOutputStream()
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = try {
                                input.read(buf)
                            } catch (_: Exception) {
                                -1
                            }
                            if (n < 0) break
                            try {
                                output.write(buf, 0, n)
                                output.flush()
                            } catch (_: Exception) {
                                break
                            }
                        }
                    }
                }
            }
        }
        return server
    }

    /** UDP echo socket on loopback; returns it (caller closes). */
    protected fun startUdpEcho(): DatagramSocket {
        val socket = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true, name = "echo-udp") {
            val buf = ByteArray(65535)
            while (!socket.isClosed) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (_: Exception) {
                    break
                }
                try {
                    socket.send(DatagramPacket(packet.data, packet.length, packet.address, packet.port))
                } catch (_: Exception) {
                    break
                }
            }
        }
        return socket
    }

    protected fun dnsQuery(name: String): ByteArray = DnsCodec.buildQuery(0x1234, name, DnsCodec.TYPE_A)

    companion object {
        const val TUN_IP = "192.0.2.1"
        const val FAKE_DNS = "192.0.2.2"
        const val CLIENT_IP = "192.0.2.45"
        const val CLIENT_PORT = 40123
    }
}

/** Parses a written packet as IPv4+TCP, or null. */
internal fun tcpOf(packet: ByteArray): IpPacket.Tcp? {
    val parsed = IpPacket.parse(packet, packet.size) ?: return null
    if (parsed.protocol != IpPacket.PROTO_TCP) return null
    return IpPacket.tcp(parsed)
}

internal fun udpOf(packet: ByteArray): IpPacket.Udp? {
    val parsed = IpPacket.parse(packet, packet.size) ?: return null
    if (parsed.protocol != IpPacket.PROTO_UDP) return null
    return IpPacket.udp(parsed)
}

internal fun tcpPayload(packet: ByteArray): ByteArray {
    val parsed = IpPacket.parse(packet, packet.size)!!
    val seg = IpPacket.tcp(parsed)!!
    return packet.copyOfRange(seg.payloadOffset, seg.payloadOffset + seg.payloadLength)
}
