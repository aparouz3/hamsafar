package hamsafar.domain.net

/**
 * Shared byte budget for every [TcpRelay] send buffer. A relay reserves
 * bytes when it accepts upstream data and releases them when the client
 * acknowledges those bytes or the flow closes, so the total of all per-flow
 * buffers on a small phone stays bounded no matter how many flows exist.
 */
class FlowBudget(private val maxBytes: Int) {
    private var used = 0

    @Synchronized
    fun tryReserve(n: Int): Boolean {
        if (n <= 0) return true
        if (used.toLong() + n > maxBytes) return false
        used += n
        return true
    }

    @Synchronized
    fun release(n: Int) {
        used = (used - n).coerceAtLeast(0)
    }

    @Synchronized
    fun usedBytes(): Int = used

    @Synchronized
    fun available(): Int = (maxBytes - used).coerceAtLeast(0)
}

/**
 * Bounded TUN write queue between the engine threads and the writer.
 *
 * [offer] never blocks: it returns false when the queue is full and counts
 * the event, so senders can apply flow control instead of silently dropping
 * packets. The high-water mark and counters feed the 30 s stats line.
 */
class WriteQueue(private val capacity: Int) {
    private val queue = java.util.concurrent.LinkedBlockingQueue<ByteArray>(capacity)

    @Volatile
    var fullEvents = 0L
        private set

    @Volatile
    var highWater = 0
        private set

    @Volatile
    var maxDepth = 0
        private set

    fun offer(packet: ByteArray): Boolean {
        val ok = queue.offer(packet)
        if (!ok) {
            fullEvents++
            return false
        }
        val depth = queue.size
        if (depth > maxDepth) maxDepth = depth
        if (depth > highWater) highWater = depth
        return true
    }

    /** Polls up to [timeoutMs]; returns null on timeout. */
    fun poll(timeoutMs: Long): ByteArray? = queue.poll(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)

    fun depth(): Int = queue.size

    /** High-water mark since the last reset; also resets it. */
    fun takeHighWater(): Int {
        val hw = highWater
        highWater = 0
        return hw
    }

    fun drainTo(out: MutableCollection<ByteArray>) {
        queue.drainTo(out)
    }
}
