package hamsafar.engine

import java.io.Closeable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * In-memory TUN for tests: the engine reads packets from [inbound] exactly
 * like it reads from the Android fd, and every packet it writes lands in
 * [outbound] for the test to parse.
 */
class InMemoryPacketDevice(
    private val readTimeoutMs: Long = 20
) : PacketDevice, Closeable {

    private val inbound = LinkedBlockingQueue<ByteArray>()

    /** Packets the engine sent to "the network side" (i.e. towards apps). */
    val outbound = LinkedBlockingQueue<ByteArray>()

    @Volatile
    private var closed = false

    /** Artificial per-read latency, to exercise backpressure. */
    @Volatile
    var readDelayMs: Long = 0

    val injectedCount: Int get() = inbound.size

    fun inject(packet: ByteArray) {
        inbound.put(packet)
    }

    override fun read(buf: ByteArray): Int {
        if (closed) return -1
        val packet = inbound.poll(readTimeoutMs, TimeUnit.MILLISECONDS) ?: return 0
        if (closed) return -1
        val delay = readDelayMs
        if (delay > 0) Thread.sleep(delay)
        packet.copyInto(buf)
        return packet.size
    }

    override fun write(buf: ByteArray, offset: Int, length: Int) {
        if (closed) return
        outbound.put(buf.copyOfRange(offset, offset + length))
    }

    override fun close() {
        closed = true
    }

    /** Blocks until a written packet satisfies [predicate], or null on timeout. */
    fun awaitPacket(timeoutMs: Long = 5_000, predicate: (ByteArray) -> Boolean = { true }): ByteArray? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val left = deadline - System.currentTimeMillis()
            val p = outbound.poll(left.coerceAtLeast(1), TimeUnit.MILLISECONDS) ?: return null
            if (predicate(p)) return p
        }
        return null
    }
}
