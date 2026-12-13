package hamsafar.desktop.win

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import java.io.File
import com.sun.jna.ptr.IntByReference
import hamsafar.engine.PacketDevice

/**
 * Wintun session as a [PacketDevice]. Uses only functions documented in
 * `wintun.h` 0.14.1 (vendored, SHA-256 pinned):
 *
 * - WintunCreateAdapter -> adapter handle
 * - WintunStartSession(RING_CAPACITY) -> session
 * - WintunGetReadWaitEvent -> event signalled when a packet arrives
 * - WintunReceivePacket / WintunReleaseReceivePacket (must copy before release)
 * - WintunAllocateSendPacket (null = ring full) / WintunSendPacket
 *
 * Read contract matches the engine: >0 length, 0 nothing yet, <0 closed.
 * The read wait event is waited on with a 200 ms timeout so [close] is
 * honoured promptly without a busy loop.
 */
class WintunDevice private constructor(
    private val lib: WintunLib,
    private val adapter: Pointer,
    private val session: Pointer,
    private val readEvent: Pointer,
    private val kernel: Kernel32Lib,
    val luid: Long,
    private val log: (String) -> Unit
) : PacketDevice {

    @Volatile private var closed = false
    private val sizeRef = IntByReference(0)
    /** Driver version reported when the adapter was opened ("0.14.1"). */
    var driverVersion: String = ""
        private set

    override fun read(buf: ByteArray): Int {
        if (closed) return -1
        while (!closed) {
            val packet: Pointer? = lib.WintunReceivePacket(session, sizeRef)
            if (packet != null) {
                val len = sizeRef.value
                if (len <= 0) {
                    lib.WintunReleaseReceivePacket(session, packet)
                    return 0
                }
                val copy = minOf(len, buf.size)
                packet.read(0, buf, 0, copy)
                lib.WintunReleaseReceivePacket(session, packet)
                return copy
            }
            val err = kernel.GetLastError()
            if (err != ERROR_NO_MORE_ITEMS) {
                // A real error (e.g. ERROR_HANDLE_EOF after session end).
                log("wintun-read err=${WinError.describe(err)}")
                return -1
            }
            kernel.WaitForSingleObject(readEvent, WAIT_SLICE_MS)
        }
        return -1
    }

    /**
     * One bounded read for diagnostics and the CI smoke test: returns the
     * packet length, 0 for an empty packet, -1 for a closed device or a real
     * error, and -2 when nothing arrived within [waitForMs].
     */
    fun tryRead(buf: ByteArray, waitForMs: Int): Int {
        val deadline = System.currentTimeMillis() + waitForMs
        while (!closed) {
            val packet: Pointer? = lib.WintunReceivePacket(session, sizeRef)
            if (packet != null) {
                val len = sizeRef.value
                lib.WintunReleaseReceivePacket(session, packet)
                if (len <= 0) return 0
                return minOf(len, buf.size)
            }
            val err = kernel.GetLastError()
            if (err != ERROR_NO_MORE_ITEMS) {
                log("wintun-read err=${WinError.describe(err)}")
                return -1
            }
            if (System.currentTimeMillis() >= deadline) return -2
            kernel.WaitForSingleObject(readEvent, WAIT_SLICE_MS)
        }
        return -1
    }

    override fun write(buf: ByteArray, offset: Int, length: Int) {
        if (closed || length <= 0) return
        var attempts = 0
        while (!closed && attempts < SEND_ATTEMPTS) {
            val packet = lib.WintunAllocateSendPacket(session, length)
            if (packet != null) {
                packet.write(0, buf, offset, length)
                lib.WintunSendPacket(session, packet)
                return
            }
            // Ring full: back off briefly instead of spinning.
            attempts++
            if (attempts < SEND_ATTEMPTS) Thread.sleep(1)
        }
        if (attempts >= SEND_ATTEMPTS) log("wintun-send drop len=$length reason=ring-full")
    }

    override fun flush() = Unit

    override fun close() {
        if (closed) return
        closed = true
        runCatching { kernel.SetEvent(readEvent) }
        runCatching { lib.WintunEndSession(session) }
        runCatching { lib.WintunCloseAdapter(adapter) }
        log("wintun-close")
    }

    companion object {
        const val ADAPTER_NAME = "Shahrah"
        const val TUNNEL_TYPE = "Shahrah"
        const val ADAPTER_GUID = "9f8a0c2e-3b41-4e77-9a55-6c1d2e708b31"
        /** Ring capacity: 0x40000 is the documented minimum; 4 MiB is plenty. */
        const val RING_CAPACITY = 0x400000
        private const val ERROR_NO_MORE_ITEMS = 259
        private const val WAIT_SLICE_MS = 200
        private const val SEND_ATTEMPTS = 50

        /**
         * Loads the vendored DLL from next to the launcher first: JNA's own
         * search does not include the exe directory, and putting the app dir
         * on PATH would be a system-wide side effect. Falls back to plain
         * "wintun" (works when the DLL was installed system-wide).
         */
        private fun loadWintun(): WintunLib {
            for (c in candidateFiles()) {
                if (c.isFile) return Native.load(c.absolutePath, WintunLib::class.java)
            }
            return Native.load(NativeLibs.WINTUN, WintunLib::class.java)
        }

        fun driverVersion(): String? = runCatching {
            val v = loadWintun().WintunGetRunningDriverVersion()
            if (v == 0) null else "${(v ushr 16) and 0xFFFF}.${(v ushr 8) and 0xFF}.${v and 0xFF}"
        }.getOrNull()

        /**
         * What the self-test needs: whether the DLL could be loaded at all
         * (the answer that matters before Connect), where it came from, and
         * the driver version once the driver is actually running. The version
         * is 0 while no Shahrah adapter has ever started, which is normal on a
         * fresh machine and must not be reported as a missing DLL.
         */
        data class DllState(val dllPath: String?, val driverVersion: String?, val error: String?)

        fun dllState(): DllState = try {
            val v = loadWintun().WintunGetRunningDriverVersion()
            val pretty = if (v == 0) null else "${(v ushr 16) and 0xFFFF}.${(v ushr 8) and 0xFF}.${v and 0xFF}"
            DllState(dllPath()?.absolutePath, pretty, null)
        } catch (e: Throwable) {
            DllState(dllPath()?.absolutePath, null, "${e.javaClass.simpleName}: ${e.message}")
        }

        /**
         * The DLL is shipped as a jar resource (the packaging step only accepts
         * files inside the Compose appResources platform directories) and
         * unpacked to %LOCALAPPDATA%\Shahrah\bin on first use, together with
         * the notices the Wintun licence requires to travel with the binary.
         * Loading from an absolute path keeps the app directory out of PATH.
         */
        private fun extractBundledDll(): File? {
            val base = System.getenv("LOCALAPPDATA") ?: System.getProperty("java.io.tmpdir")
            val dir = File(base, "Shahrah" + File.separator + "bin")
            val target = File(dir, "wintun.dll")
            return try {
                val bytes = WintunDevice::class.java.classLoader
                    .getResourceAsStream("win/wintun.dll")?.use { it.readBytes() }
                    ?: return null
                if (!dir.isDirectory && !dir.mkdirs()) return null
                if (!target.isFile || target.length() != bytes.size.toLong()) {
                    val tmp = File(dir, "wintun.dll.tmp")
                    tmp.writeBytes(bytes)
                    if (target.exists() && !target.delete()) return target
                    if (!tmp.renameTo(target)) return target
                }
                for (name in listOf("NOTICE.txt", "WINTUN-LICENSE.txt")) {
                    val out = File(dir, name)
                    if (!out.isFile) {
                        WintunDevice::class.java.classLoader
                            .getResourceAsStream("win/" + name)?.use { out.writeBytes(it.readBytes()) }
                    }
                }
                target.takeIf { it.isFile }
            } catch (_: Throwable) {
                null
            }
        }

        /** First existing candidate file; null means the loader fell back to PATH. */
        fun dllPath(): File? = candidateFiles().firstOrNull { it.isFile }

        private fun candidateFiles(): List<File> {
            val exeDir = runCatching {
                File(ProcessHandle.current().info().command().orElse("")).parentFile
            }.getOrNull()
            return listOfNotNull(
                exeDir?.let { File(it, "wintun.dll") },
                extractBundledDll(),
                System.getProperty("jna.library.path")?.let { File(it, "wintun.dll") },
                File("wintun.dll").absoluteFile
            )
        }

        fun create(log: (String) -> Unit): WintunDevice {
            val lib = loadWintun()
            val kernel = Native.load(NativeLibs.KERNEL32, Kernel32Lib::class.java)
            val guid = Guid.parse(ADAPTER_GUID)
            var adapter = lib.WintunOpenAdapter(WString(ADAPTER_NAME))
            if (adapter == null) {
                adapter = lib.WintunCreateAdapter(WString(ADAPTER_NAME), WString(TUNNEL_TYPE), guid)
            }
            if (adapter == null) {
                val err = kernel.GetLastError()
                throw WinApiException("WintunCreateAdapter failed: ${WinError.describe(err)}", err)
            }
            val session = lib.WintunStartSession(adapter, RING_CAPACITY)
            if (session == null) {
                val err = kernel.GetLastError()
                lib.WintunCloseAdapter(adapter)
                throw WinApiException("WintunStartSession failed: ${WinError.describe(err)}", err)
            }
            val event = lib.WintunGetReadWaitEvent(session)
            if (event == null) {
                val err = kernel.GetLastError()
                lib.WintunEndSession(session)
                lib.WintunCloseAdapter(adapter)
                throw WinApiException("WintunGetReadWaitEvent failed: ${WinError.describe(err)}", err)
            }
            val luid = NetLuid()
            lib.WintunGetAdapterLUID(adapter, luid)
            val version = runCatching { lib.WintunGetRunningDriverVersion() }.getOrDefault(0)
            val pretty = if (version == 0) "unknown" else
                "${(version ushr 16) and 0xFFFF}.${(version ushr 8) and 0xFF}.${version and 0xFF}"
            val dev = WintunDevice(lib, adapter, session, event, kernel, luid.value, log)
            dev.driverVersion = pretty
            log("wintun-open adapter=$ADAPTER_NAME driver=$pretty luid=${luid.value}")
            log("wintun-session capacity=$RING_CAPACITY")
            return dev
        }
    }
}
