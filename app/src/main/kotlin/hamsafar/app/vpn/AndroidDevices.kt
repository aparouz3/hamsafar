package hamsafar.app.vpn

import android.net.VpnService
import hamsafar.domain.FlowInfo
import hamsafar.engine.FlowOwner
import hamsafar.engine.FlowOwnerResolver
import hamsafar.engine.PacketDevice
import hamsafar.engine.SocketProtector
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.DatagramSocket
import java.net.Socket

/**
 * Android TUN fd as a [PacketDevice]. `FileInputStream.read` blocks on the
 * fd, which is exactly the semantics the engine's read loop expects, and the
 * two streams share one fd so closing either closes the device.
 */
class FdPacketDevice(
    private val input: FileInputStream,
    private val output: FileOutputStream
) : PacketDevice {

    @Volatile
    private var closed = false

    override fun read(buf: ByteArray): Int {
        if (closed) return -1
        return try {
            input.read(buf)
        } catch (_: IOException) {
            -1
        }
    }

    override fun write(buf: ByteArray, offset: Int, length: Int) {
        if (closed) return
        try {
            output.write(buf, offset, length)
        } catch (_: IOException) {
            // The engine stops when read returns < 0; a failed write is
            // visible in the flow logs as a stuck flow.
        }
    }

    override fun flush() {
        if (closed) return
        try {
            output.flush()
        } catch (_: IOException) {
        }
    }

    override fun close() {
        closed = true
        try {
            input.close()
        } catch (_: IOException) {
        }
        try {
            output.close()
        } catch (_: IOException) {
        }
    }
}

/** `VpnService.protect` as a [SocketProtector]. */
class VpnServiceSocketProtector(private val vpn: VpnService) : SocketProtector {
    override fun protect(socket: Socket): Boolean = vpn.protect(socket)
    override fun protect(datagram: DatagramSocket): Boolean = vpn.protect(datagram)
}

/**
 * Android flow ownership: uid from `getConnectionOwnerUid`, package name from
 * `PackageManager`. Explicit lambdas so LAN-client pseudo apps and tests can
 * inject their own lookups.
 */
class AndroidFlowOwnerResolver(
    private val uidLookup: (FlowInfo.Protocol, String, Int, String, Int) -> Int,
    private val packageLookup: (Int) -> String?
) : FlowOwnerResolver {
    override fun resolve(
        protocol: FlowInfo.Protocol,
        srcIp: String,
        srcPort: Int,
        dstIp: String,
        dstPort: Int
    ): FlowOwner {
        val uid = uidLookup(protocol, srcIp, srcPort, dstIp, dstPort)
        val pkg = if (uid >= 0) packageLookup(uid) else null
        return FlowOwner(uid = uid, appId = pkg)
    }
}
