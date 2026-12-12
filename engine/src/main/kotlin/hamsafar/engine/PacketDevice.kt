package hamsafar.engine

import hamsafar.domain.FlowInfo
import java.io.Closeable
import java.net.DatagramSocket
import java.net.Socket

/**
 * The packet side of the tunnel: whatever moves raw IP packets in and out
 * (Android TUN fd, Wintun session, an in-memory queue in tests).
 *
 * [read] blocks until at least one packet is available. A positive return
 * is the packet length in [buf]; 0 means "nothing, retry"; a negative value
 * means the device is closed and the engine must stop reading.
 */
interface PacketDevice : Closeable {

    fun read(buf: ByteArray): Int

    fun write(buf: ByteArray, offset: Int, length: Int)

    /** Called after a batch of writes; a no-op unless the device buffers. */
    fun flush() {}

    override fun close()
}

/**
 * Keeps the engine's own sockets outside the tunnel. On Android this is
 * `VpnService.protect`; on Windows it is the unicast-interface / route
 * trick. Must return false (never throw) when protection fails, the engine
 * treats that as a failed dial and logs it.
 */
interface SocketProtector {

    fun protect(socket: Socket): Boolean

    fun protect(datagram: DatagramSocket): Boolean
}

/** Owner of a flow: Android uid, or a platform-normalized app id. */
data class FlowOwner(
    /** Android uid, -1 when unknown. */
    val uid: Int = -1,
    /** App identifier matched against route entries (`com.foo` / `exe:chrome.exe`). */
    val appId: String? = null
) {
    companion object {
        val UNKNOWN = FlowOwner()
    }
}

/**
 * Maps a flow 5-tuple to the process that created it. Windows has no uid,
 * so implementations return a normalized `exe:<name>` id there; returning
 * [FlowOwner.UNKNOWN] is always allowed and unmatched rules fall through
 * to domain/IP/port matching.
 */
interface FlowOwnerResolver {

    fun resolve(
        protocol: FlowInfo.Protocol,
        srcIp: String,
        srcPort: Int,
        dstIp: String,
        dstPort: Int
    ): FlowOwner
}
