package hamsafar.desktop.win

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference

/**
 * Raw bindings. Every declaration below was checked against the official
 * `wintun.h` of the vendored 0.14.1 release or Microsoft Learn; the mapping
 * table and the docs page for each call live in docs/WINDOWS.md. Nothing here
 * is guessed: if a symbol is absent the call site logs the error and fails
 * closed.
 *
 * All objects are created lazily so the class loads fine on the Linux build
 * box (which never links these libraries).
 */
internal object NativeLibs {

    val isWindows: Boolean =
        System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    val WINTUN = "wintun"
    val IPHLPAPI = "iphlpapi"
    val KERNEL32 = "kernel32"
    val WS2_32 = "ws2_32"
    val WININET = "wininet"

    fun nativeLoad(name: String): Library? =
        runCatching { Native.load(name, Library::class.java) }.getOrNull()
}

/** `GUID` from `guiddef.h`: 16 bytes, 4/2/2/8. */
@Structure.FieldOrder("data1", "data2", "data3", "data4")
class Guid : Structure() {
    @JvmField var data1: Int = 0
    @JvmField var data2: Short = 0
    @JvmField var data3: Short = 0
    @JvmField var data4: ByteArray = ByteArray(8)

    companion object {
        fun parse(s: String): Guid {
            val hex = s.replace("{", "").replace("}", "").replace("-", "")
            require(hex.length == 32) { "bad guid" }
            fun b(i: Int) = hex.substring(i, i + 2).toInt(16).toByte()
            val data1 = ((b(0).toInt() and 0xFF) shl 24) or ((b(1).toInt() and 0xFF) shl 16) or
                ((b(2).toInt() and 0xFF) shl 8) or (b(3).toInt() and 0xFF)
            val data2 = (((b(4).toInt() and 0xFF) shl 8) or (b(5).toInt() and 0xFF)).toShort()
            val data3 = (((b(6).toInt() and 0xFF) shl 8) or (b(7).toInt() and 0xFF)).toShort()
            return Guid().also {
                it.data1 = data1
                it.data2 = data2
                it.data3 = data3
                it.data4 = ByteArray(8) { i -> b(8 + i) }
                it.write()
            }
        }
    }
}

/** NET_LUID: 64-bit union, only the value matters here. */
@Structure.FieldOrder("value")
class NetLuid : Structure() {
    @JvmField var value: Long = 0
}

/**
 * MIB_TCPROW_OWNER_PID. Fields are DWORDs; local/remote ports are in the low
 * 16 bits of the DWORD in network byte order (see GetExtendedTcpTable docs).
 */
@Structure.FieldOrder("state", "localAddr", "localPort", "remoteAddr", "remotePort", "pid")
class MibTcpRowOwnerPid : Structure() {
    /** Reads a row that already lives inside the table buffer at [p]. */
    constructor(p: Pointer) : super(p)

    @JvmField var state: Int = 0
    @JvmField var localAddr: Int = 0
    @JvmField var localPort: Int = 0
    @JvmField var remoteAddr: Int = 0
    @JvmField var remotePort: Int = 0
    @JvmField var pid: Int = 0
}

@Structure.FieldOrder("localAddr", "localPort", "pid")
class MibUdpRowOwnerPid : Structure() {
    constructor(p: Pointer) : super(p)

    @JvmField var localAddr: Int = 0
    @JvmField var localPort: Int = 0
    @JvmField var pid: Int = 0
}

interface IphlpapiLib : Library {
    /** TCP_TABLE_OWNER_PID_ALL = 5 (netioapi.h / iprtrmib.h). */
    fun GetExtendedTcpTable(
        table: Pointer,
        size: IntByReference,
        order: Int,
        af: Int,
        tableClass: Int,
        reserved: Int
    ): Int

    /** UDP_TABLE_OWNER_PID = 1. */
    fun GetExtendedUdpTable(
        table: Pointer,
        size: IntByReference,
        order: Int,
        af: Int,
        tableClass: Int,
        reserved: Int
    ): Int
}

interface Kernel32Lib : Library {
    fun OpenProcess(access: Int, inherit: Int, pid: Int): Pointer
    fun QueryFullProcessImageNameW(handle: Pointer, flags: Int, buf: CharArray, size: IntByReference): Int
    fun CloseHandle(handle: Pointer): Int
    fun GetLastError(): Int
    /** WaitForSingleObject: 0x102 = WAIT_TIMEOUT, 0 = WAIT_OBJECT_0. */
    fun WaitForSingleObject(handle: Pointer, ms: Int): Int
    fun SetEvent(handle: Pointer): Int
    fun CreateEventW(attrs: Pointer?, manualReset: Int, initialState: Int, name: com.sun.jna.WString?): Pointer?
}

interface WininetLib : Library {
    /** InternetSetOptionW(NULL, INTERNET_OPTION_SETTINGS_CHANGED, NULL, 0) to broadcast. */
    fun InternetSetOptionW(h: Pointer?, option: Int, buffer: Pointer?, len: Int): Int
}

interface Shell32Lib : Library {
    /** ShellExecuteW(hwnd, "runas", file, args, dir, SW_SHOWNORMAL). */
    fun ShellExecuteW(
        hwnd: Pointer?,
        operation: WString?,
        file: WString?,
        parameters: WString?,
        directory: WString?,
        show: Int
    ): Pointer?

    /** BOOL IsUserAnAdmin(void) — shell32 (may be removed on future Windows). */
    fun IsUserAnAdmin(): Int
}

interface Ws2_32Lib : Library {
    /** int setsockopt(SOCKET, int level, int optname, const char *optval, int optlen) */
    fun setsockopt(socket: Long, level: Int, optname: Int, optval: Pointer, optlen: Int): Int
}

interface WintunLib : Library {
    fun WintunCreateAdapter(name: WString, tunnelType: WString, requestedGuid: Guid?): Pointer?
    fun WintunOpenAdapter(name: WString): Pointer?
    fun WintunCloseAdapter(adapter: Pointer)
    fun WintunStartSession(adapter: Pointer, capacity: Int): Pointer?
    fun WintunEndSession(session: Pointer)
    fun WintunGetReadWaitEvent(session: Pointer): Pointer?
    fun WintunReceivePacket(session: Pointer, packetSize: IntByReference): Pointer?
    fun WintunReleaseReceivePacket(session: Pointer, packet: Pointer)
    fun WintunAllocateSendPacket(session: Pointer, packetSize: Int): Pointer?
    fun WintunSendPacket(session: Pointer, packet: Pointer)
    fun WintunGetAdapterLUID(adapter: Pointer, luid: NetLuid)
    fun WintunGetRunningDriverVersion(): Int
}

/** Errors surfaced with both the numeric code and a readable line. */
class WinApiException(message: String, val code: Int = 0) : RuntimeException(
    if (code == 0) message else "$message (Win32 error $code)"
)

internal object WinError {
    fun describe(code: Int): String = when (code) {
        0 -> "success"
        5 -> "access denied (run elevated?)"
        6 -> "invalid handle"
        13 -> "invalid data"
        87 -> "invalid parameter"
        122 -> "insufficient buffer"
        183 -> "already exists"
        1168 -> "element not found"
        10013 -> "WSAEACCES"
        10022 -> "WSAEINVAL"
        10038 -> "WSAENOTSOCK"
        10047 -> "WSAEAFNOSUPPORT"
        else -> "error $code"
    }
}
