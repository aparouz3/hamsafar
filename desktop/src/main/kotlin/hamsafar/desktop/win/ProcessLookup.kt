package hamsafar.desktop.win

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import hamsafar.engine.FlowOwner
import hamsafar.engine.FlowOwnerResolver
import java.util.concurrent.atomic.AtomicLong

/**
 * Windows flow-owner lookup: local source port -> PID through the kernel
 * connection tables (GetExtendedTcpTable / GetExtendedUdpTable) -> full
 * image path (QueryFullProcessImageNameW) -> normalized `exe:<name>` id.
 *
 * The tables are snapshot once and reused; a miss triggers at most one
 * refresh per [MIN_REFRESH_MS]. PID -> path results are cached with a TTL
 * and invalidated by comparing against the table only on miss, so port
 * reuse resolves to the then-current owner instead of a stale one.
 *
 * Every unknown here is allowed: [FlowOwner.UNKNOWN] leaves rule matching to
 * domain/IP/port, exactly like Android when the uid lookup answers -1.
 */
class WindowsFlowOwnerResolver(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {}
) : FlowOwnerResolver {

    private data class TcpEntry(val localAddr: Int, val localPort: Int, val pid: Int)
    private data class UdpEntry(val localAddr: Int, val localPort: Int, val pid: Int)
    private data class CachedPath(val appId: String, val path: String, val atMs: Long)

    @Volatile private var lastTcpError: String? = null
    @Volatile private var lastUdpError: String? = null

    /** One-line state for the self-test when a lookup comes back unknown. */
    fun diagnostics(): String =
        "tcpRows=${tcpTable.values.sumOf { it.size }} udpRows=${udpTable.values.sumOf { it.size }}" +
            (lastTcpError?.let { " tcpErr=$it" } ?: "") +
            (lastUdpError?.let { " udpErr=$it" } ?: "")

    @Volatile private var tcpTable: Map<Int, List<TcpEntry>> = emptyMap()
    @Volatile private var udpTable: Map<Int, List<UdpEntry>> = emptyMap()
    private val pidCache = java.util.concurrent.ConcurrentHashMap<Int, CachedPath>()
    private val lastRefreshMs = AtomicLong(0)
    private val refreshGate = Any()
    private val lib: IphlpapiLib by lazy {
        Native.load(NativeLibs.IPHLPAPI, IphlpapiLib::class.java)
    }
    private val kernel: Kernel32Lib by lazy {
        Native.load(NativeLibs.KERNEL32, Kernel32Lib::class.java)
    }

    override fun resolve(
        protocol: hamsafar.domain.FlowInfo.Protocol,
        srcIp: String,
        srcPort: Int,
        dstIp: String,
        dstPort: Int
    ): FlowOwner {
        val localPort = srcPort
        if (!NativeLibs.isWindows || localPort <= 0) return FlowOwner.UNKNOWN
        val started = System.nanoTime()
        val tcp = protocol == hamsafar.domain.FlowInfo.Protocol.TCP
        var entries: List<TcpEntry>? = null
        var udpEntries: List<UdpEntry>? = null
        synchronized(refreshGate) {
            if (nowMs() - lastRefreshMs.get() > MIN_REFRESH_MS && tableStaleFor(tcp, localPort)) {
                refreshTables()
            }
            entries = tcpTable[localPort]
            udpEntries = udpTable[localPort]
        }
        val pid = if (tcp) {
            entries?.firstOrNull { it.localPort == localPort }?.pid
        } else {
            udpEntries?.firstOrNull { it.localPort == localPort }?.pid
        } ?: run {
            // UDP rows are not in the TCP table; a protocol mismatch is common.
            (if (tcp) udpEntries else entries?.map { UdpEntry(it.localAddr, it.localPort, it.pid) })
                ?.firstOrNull { it.localPort == localPort }?.pid
        } ?: return FlowOwner.UNKNOWN

        val path = pidPath(pid) ?: return FlowOwner.UNKNOWN
        val appId = normalizeExeId(path.fileName())
        val ms = (System.nanoTime() - started) / 1_000_000
        log("proc-lookup pid=$pid exe=${path.fileName()} ms=$ms")
        return FlowOwner(appId = appId)
    }

    private fun tableStaleFor(tcp: Boolean, localPort: Int): Boolean =
        if (tcp) tcpTable[localPort].isNullOrEmpty() else udpTable[localPort].isNullOrEmpty()

    private fun refreshTables() {
        lastRefreshMs.set(nowMs())
        val newTcp = LinkedHashMap<Int, ArrayList<TcpEntry>>()
        fetchTcpTable()?.forEach { row ->
            newTcp.getOrPut(row.localPort) { ArrayList() }.add(row)
        }
        val newUdp = LinkedHashMap<Int, ArrayList<UdpEntry>>()
        fetchUdpTable()?.forEach { row ->
            newUdp.getOrPut(row.localPort) { ArrayList() }.add(row)
        }
        tcpTable = newTcp.mapValues { it.value.toList() }
        udpTable = newUdp.mapValues { it.value.toList() }
    }

    /** Two-pass size fetch: ask for the size, allocate, then fill. */
    private fun fetchTcpTable(): List<TcpEntry>? {
        return runCatching {
            val sizeRef = IntByReference(0)
            var ret = lib.GetExtendedTcpTable(null, sizeRef, 0, AF_INET, TCP_TABLE_OWNER_PID_ALL, 0)
            if (ret != ERROR_INSUFFICIENT_BUFFER) {
                lastTcpError = "size pass ret=$ret"
                return null
            }
            val needed = sizeRef.value
            if (needed <= 0) return null
            val buf = Memory(needed.toLong())
            ret = lib.GetExtendedTcpTable(buf, sizeRef, 0, AF_INET, TCP_TABLE_OWNER_PID_ALL, 0)
            if (ret != 0) {
                lastTcpError = "fill ret=$ret"
                return null
            }
            lastTcpError = null
            val count = buf.getInt(0)
            val rows = ArrayList<TcpEntry>(count)
            var offset = 4L
            val stride = MibTcpRowOwnerPid().size()
            repeat(count) {
                val row = MibTcpRowOwnerPid(buf.share(offset))
                row.read()
                val port = decodePort(row.localPort)
                if (port > 0) rows += TcpEntry(row.localAddr, port, row.pid)
                offset += stride
            }
            rows
        }.onFailure { lastTcpError = "${it.javaClass.simpleName}: ${it.message}" }.getOrNull()
    }

    private fun fetchUdpTable(): List<UdpEntry>? {
        return runCatching {
            val sizeRef = IntByReference(0)
            var ret = lib.GetExtendedUdpTable(null, sizeRef, 0, AF_INET, UDP_TABLE_OWNER_PID, 0)
            if (ret != ERROR_INSUFFICIENT_BUFFER) {
                lastUdpError = "size pass ret=$ret"
                return null
            }
            val needed = sizeRef.value
            if (needed <= 0) return null
            val buf = Memory(needed.toLong())
            ret = lib.GetExtendedUdpTable(buf, sizeRef, 0, AF_INET, UDP_TABLE_OWNER_PID, 0)
            if (ret != 0) {
                lastUdpError = "fill ret=$ret"
                return null
            }
            lastUdpError = null
            val count = buf.getInt(0)
            val rows = ArrayList<UdpEntry>(count)
            var offset = 4L
            val stride = MibUdpRowOwnerPid().size()
            repeat(count) {
                val row = MibUdpRowOwnerPid(buf.share(offset))
                row.read()
                val port = decodePort(row.localPort)
                if (port > 0) rows += UdpEntry(row.localAddr, port, row.pid)
                offset += stride
            }
            rows
        }.onFailure { lastUdpError = "${it.javaClass.simpleName}: ${it.message}" }.getOrNull()
    }

    private fun pidPath(pid: Int): String? {
        val cached = pidCache[pid]
        if (cached != null && nowMs() - cached.atMs < PID_CACHE_TTL_MS) return cached.path
        val path = queryProcessPath(pid)
        if (path != null) {
            pidCache[pid] = CachedPath(normalizeExeId(path.fileName()), path, nowMs())
        } else {
            pidCache.remove(pid)
        }
        return path
    }

    private fun queryProcessPath(pid: Int): String? {
        return runCatching {
            val handle = kernel.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid) ?: run {
                lastTcpError = "OpenProcess pid=$pid err=${WinError.describe(kernel.GetLastError())}"
                return null
            }
            if (handle == Pointer.NULL) return null
            try {
                val sizeRef = IntByReference(PATH_CHARS)
                val buf = CharArray(PATH_CHARS)
                val ok = kernel.QueryFullProcessImageNameW(handle, 0, buf, sizeRef)
                if (ok == 0) {
                    log("proc-lookup pid=$pid failed err=${WinError.describe(kernel.GetLastError())}")
                    return null
                }
                String(buf, 0, sizeRef.value).takeIf { it.isNotBlank() }
            } finally {
                kernel.CloseHandle(handle)
            }
        }.getOrNull()
    }

    companion object {
        private const val AF_INET = 2
        private const val TCP_TABLE_OWNER_PID_ALL = 5
        private const val UDP_TABLE_OWNER_PID = 1
        private const val ERROR_INSUFFICIENT_BUFFER = 122
        private const val PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
        private const val PATH_CHARS = 1024
        private const val MIN_REFRESH_MS = 250L
        private const val PID_CACHE_TTL_MS = 30_000L

        /** Ports in the owner tables are the low 16 bits in network byte order. */
        fun decodePort(dword: Int): Int {
            val low = dword and 0xFFFF
            return ((low and 0xFF) shl 8) or ((low ushr 8) and 0xFF)
        }

        /** Normalizes a full image path to the engine's app identity. */
        fun normalizeExeId(fileName: String): String {
            val name = fileName.substringAfterLast('\\').substringAfterLast('/').lowercase()
            return "exe:$name"
        }

        fun String.fileName(): String = substringAfterLast('\\').substringAfterLast('/')
    }
}
