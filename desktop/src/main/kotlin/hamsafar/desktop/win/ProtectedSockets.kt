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
            var cls: Class<*>? = target.javaClass
            while (cls != null) {
                val implField = runCatching { cls.getDeclaredField("impl") }.getOrNull()
                if (implField != null) {
                    val impl = runCatching {
                        implField.isAccessible = true
                        implField.get(target)
                    }.getOrElse { return "impl field not accessible: ${it.javaClass.simpleName}" }
                        ?: return "impl is null"
                    var implCls: Class<*>? = impl.javaClass
                    while (implCls != null && implCls != Any::class.java) {
                        val fdField = runCatching { implCls.getDeclaredField("fd") }.getOrNull()
                        if (fdField != null) {
                            val fd = runCatching {
                                fdField.isAccessible = true
                                fdField.get(impl)
                            }.getOrElse { return "fd field not accessible: ${it.javaClass.simpleName}" }
                                ?: return "fd is null"
                            return "fd found: ${describeFd(fd as FileDescriptor)}"
                        }
                        implCls = implCls.superclass
                    }
                    return "no fd field in ${impl.javaClass.name} hierarchy"
                }
                cls = cls.superclass
            }
            return "no impl field in ${target.javaClass.name} hierarchy"
        }

        private fun describeFd(fd: FileDescriptor): String {
            for (name in listOf("handle", "fdVal", "fd")) {
                val field = runCatching { FileDescriptor::class.java.getDeclaredField(name) }.getOrNull()
                    ?: continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(fd)
                }.getOrElse { return "$name not accessible" }
                return "$name=$value"
            }
            return "no handle/fdVal/fd field"
        }

        private fun fileDescriptorOf(target: Any): FileDescriptor? {
            var cls: Class<*>? = target.javaClass
            while (cls != null) {
                val implField = runCatching { cls.getDeclaredField("impl") }.getOrNull()
                if (implField != null) {
                    implField.isAccessible = true
                    val impl = implField.get(target) ?: return null
                    var implCls: Class<*>? = impl.javaClass
                    while (implCls != null && implCls != Any::class.java) {
                        val fdField = runCatching { implCls.getDeclaredField("fd") }.getOrNull()
                        if (fdField != null) {
                            fdField.isAccessible = true
                            return fdField.get(impl) as? FileDescriptor
                        }
                        implCls = implCls.superclass
                    }
                }
                cls = cls.superclass
            }
            return null
        }

        private fun handleOf(fd: FileDescriptor): Long? {
            for (name in listOf("handle", "fdVal", "fd")) {
                val field = runCatching { FileDescriptor::class.java.getDeclaredField(name) }.getOrNull()
                if (field == null) continue
                field.isAccessible = true
                val value = field.get(fd) ?: continue
                val asLong = when (value) {
                    is Long -> value
                    is Int -> value.toLong()
                    else -> continue
                }
                if (asLong != 0L) return asLong
            }
            return null
        }
    }
}
