package hamsafar.desktop.win

import com.sun.jna.Memory
import com.sun.jna.Native
import hamsafar.engine.SocketProtector
import java.io.FileDescriptor
import java.net.DatagramSocket
import java.net.Socket

/**
 * Keeps the tunnel's own upstream sockets on the physical interface.
 * Method chosen after the spike described in docs/WINDOWS.md: set the
 * unicast-interface socket option (`IP_UNICAST_IF`, value 31, `IPPROTO_IP`)
 * on the socket's native handle before connect, obtained reflectively from
 * `java.net.Socket`/`DatagramSocket` (the JVM is started with
 * `--add-opens=java.base/java.net=ALL-UNNAMED` and
 * `--add-opens=java.base/java.io=ALL-UNNAMED` by the jpackage launcher).
 *
 * Why not native created sockets: a JNA ws2_32 socket would need its own
 * send/recv loops and stream adapters for every dial path (DIRECT, SOCKS5
 * handshake, HTTP CONNECT, DNS datagrams) — a rewrite of working code. Why
 * not route metrics: an on-link route cannot keep one process's socket out of
 * a /1 route; the per-socket option is what Windows itself uses for this.
 *
 * The option must be set before `connect()`. Returns false on any failure
 * (engine fails the dial closed and logs `protect-fail`); never throws.
 */
class WindowsSocketProtector(
    private val ifIndex: () -> Int,
    private val log: (String) -> Unit = {}
) : SocketProtector {

    override fun protect(socket: Socket): Boolean = apply(socket, "tcp")

    override fun protect(datagram: DatagramSocket): Boolean = apply(datagram, "udp")

    private fun apply(target: Any, kind: String): Boolean {
        val index = ifIndex()
        if (index <= 0) {
            log("protect fail kind=$kind reason=no-if-index")
            return false
        }
        return try {
            val handle = socketHandle(target)
            if (handle == null || handle <= 0L) {
                log("protect fail kind=$kind reason=no-native-handle (${describeHandle(target)})")
                return false
            }
            val lib: Ws2_32Lib = Native.load(NativeLibs.WS2_32, Ws2_32Lib::class.java)
            val value = unicastIfValue(index)
            val mem = Memory(4)
            mem.setInt(0, value)
            val rc = lib.setsockopt(handle, IPPROTO_IP, IP_UNICAST_IF, mem, 4)
            if (rc != 0) {
                log("protect fail kind=$kind reason=setsockopt err=${WinError.describe(lastError())}")
                false
            } else {
                log("protect ok kind=$kind if=$index")
                true
            }
        } catch (e: Throwable) {
            log("protect fail kind=$kind reason=${e.javaClass.simpleName}:${e.message}")
            false
        }
    }

    companion object {
        /** Documented value: IPPROTO_IP-level `IP_UNICAST_IF` is 31. */
        const val IP_UNICAST_IF = 31
        const val IPPROTO_IP = 0

        /**
         * The docs require the interface index in network byte order, so on a
         * little-endian host the 32-bit value is byte-reversed before the call
         * (same conversion as the reference implementations in clash/mihomo).
         */
        fun unicastIfValue(ifIndex: Int): Int =
            ((ifIndex and 0xFF) shl 24) or
                ((ifIndex and 0xFF00) shl 8) or
                ((ifIndex ushr 8) and 0xFF00) or
                ((ifIndex ushr 24) and 0xFF)

        private fun lastError(): Int = runCatching {
            Native.load(NativeLibs.KERNEL32, Kernel32Lib::class.java).GetLastError()
        }.getOrDefault(0)

        /**
         * Reads the private native handle out of a JDK socket object:
         * Socket.impl (SocketImpl) -> SocketImpl.fd (FileDescriptor) ->
         * FileDescriptor.handle (Windows, long) or fdVal (int).
         * All fields exist in JDK 17+; access needs the two --add-opens.
         */
        fun socketHandle(target: Any): Long? {
            val fd = fileDescriptorOf(target) ?: return null
            return handleOf(fd)
        }

        /** Human-readable account of where the reflective walk stopped. */
        fun describeHandle(target: Any): String {
            val fd = fileDescriptorOf(target)
                ?: return "no FileDescriptor reachable from ${target.javaClass.name}"
            return "fd found: ${describeFd(fd)}"
        }

        private fun describeFd(fd: FileDescriptor): String {
            val details = listOf("fd", "fdVal", "handle").mapNotNull { name ->
                val field = runCatching { FileDescriptor::class.java.getDeclaredField(name) }.getOrNull()
                    ?: return@mapNotNull null
                val value = runCatching {
                    field.isAccessible = true
                    field.get(fd)
                }.getOrElse { "<${it.javaClass.simpleName}>" }
                "$name=$value"
            }
            return if (details.isEmpty()) "no fd/fdVal/handle field" else details.joinToString(" ")
        }

        /**
         * Finds the FileDescriptor that actually carries the native socket.
         * On JDK 17 a plain `new Socket()` has impl = SocksSocketImpl whose own
         * inherited `fd` is null (SOCKS is not used); the real descriptor sits
         * on the `delegate` chain (DelegatingSocketImpl.delegate ->
         * NioSocketImpl -> SocketImpl.fd). So walk `impl`/`delegate` links and
         * only accept an `fd` field whose value is a non-null FileDescriptor.
         * Needs the three --add-opens flags passed by the launcher.
         */
        private fun fileDescriptorOf(target: Any): FileDescriptor? = findFd(target, 0)

        private fun findFd(start: Any?, depth: Int): FileDescriptor? {
            if (start == null || depth > 6) return null
            var cls: Class<*>? = start.javaClass
            while (cls != null && cls != Any::class.java) {
                for (name in listOf("impl", "delegate", "fd")) {
                    val field = runCatching { cls.getDeclaredField(name) }.getOrNull() ?: continue
                    val value = runCatching {
                        field.isAccessible = true
                        field.get(start)
                    }.getOrNull() ?: continue
                    if (value is FileDescriptor) return value
                    findFd(value, depth + 1)?.let { return it }
                }
                cls = cls.superclass
            }
            return null
        }

        /**
         * Windows JDK 17 stores the socket in FileDescriptor.fd (an int, the
         * SOCKET value) and leaves `handle` at -1; copyOf on Linux uses `fd`
         * too. So accept the first positive value among fd, fdVal, handle.
         */
        private fun handleOf(fd: FileDescriptor): Long? {
            for (name in listOf("fd", "fdVal", "handle")) {
                val field = runCatching { FileDescriptor::class.java.getDeclaredField(name) }.getOrNull()
                if (field == null) continue
                field.isAccessible = true
                val value = field.get(fd) ?: continue
                val asLong = when (value) {
                    is Long -> value
                    is Int -> value.toLong()
                    else -> continue
                }
                if (asLong > 0L) return asLong
            }
            return null
        }
    }
}
