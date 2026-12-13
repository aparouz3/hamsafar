package hamsafar.desktop.win

import java.lang.reflect.Field
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * CI-only: prints the reflective layout of a connected JDK socket so the
 * socket-protection spike can see, on the real Windows JDK, which field holds
 * the native handle. Never called by the app itself.
 */
object SocketProbe {

    fun run(): String {
        val out = StringBuilder()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", listener.localPort), 2_000)
                var cls: Class<*>? = socket.javaClass
                while (cls != null && cls != Any::class.java) {
                    val f = runCatching { cls.getDeclaredField("impl") }.getOrNull()
                    if (f != null) {
                        f.isAccessible = true
                        dump(f.get(socket), "socket.impl", out, 0)
                        break
                    }
                    cls = cls.superclass
                }
            }
        }
        return out.toString()
    }

    private fun dump(o: Any?, label: String, out: StringBuilder, depth: Int) {
        if (o == null) {
            out.append("$label = null\n")
            return
        }
        if (depth > 5) return
        out.append("$label : ${o.javaClass.name}\n")
        var cls: Class<*>? = o.javaClass
        while (cls != null && cls != Any::class.java) {
            for (field in cls.declaredFields) {
                runCatching { field.isAccessible = true }
                val value = runCatching { field.get(o) }.getOrElse { "<inaccessible>" }
                val name = field.name
                val interesting = name.contains("fd", true) || name.contains("handle", true) ||
                    name.contains("delegate", true) || name.contains("channel", true)
                when {
                    value is FileDescriptorHolder -> {}
                    value is java.io.FileDescriptor -> {
                        out.append("  ${cls.simpleName}.$name (FileDescriptor) ->\n")
                        dumpFileDescriptor(value, "    ", out)
                    }
                    interesting && value != null && !value.javaClass.name.startsWith("java.") -> {}
                    interesting && value != null && (value is Long || value is Int || value is Boolean) ->
                        out.append("  ${cls.simpleName}.$name (${value.javaClass.simpleName}) = $value\n")
                    interesting && (name == "delegate" || name == "channel") -> dump(value, "  ${cls.simpleName}.$name", out, depth + 1)
                    interesting && value is String -> out.append("  ${cls.simpleName}.$name = \"$value\"\n")
                    else -> {}
                }
            }
            cls = cls.superclass
        }
    }

    private fun dumpFileDescriptor(fd: java.io.FileDescriptor, pad: String, out: StringBuilder) {
        for (name in listOf("handle", "fd", "fdVal", "parent", "append")) {
            val field: Field = runCatching { java.io.FileDescriptor::class.java.getDeclaredField(name) }.getOrNull() ?: continue
            runCatching { field.isAccessible = true }
            val value = runCatching { field.get(fd) }.getOrElse { "<inaccessible>" }
            out.append("$pad$name = $value\n")
        }
    }

    private class FileDescriptorHolder
}
