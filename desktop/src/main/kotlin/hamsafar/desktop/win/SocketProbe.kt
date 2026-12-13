package hamsafar.desktop.win

import java.io.FileDescriptor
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
                        walk(f.get(socket), "socket.impl", out, 0)
                        break
                    }
                    cls = cls.superclass
                }
            }
        }
        return out.toString()
    }

    private fun walk(o: Any?, label: String, out: StringBuilder, depth: Int) {
        if (o == null) {
            out.append("$label = null\n")
            return
        }
        if (depth > 4) return
        out.append("$label : ${o.javaClass.name}\n")
        var cls: Class<*>? = o.javaClass
        while (cls != null && cls != Any::class.java) {
            for (field in cls.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                val value = try {
                    field.isAccessible = true
                    field.get(o)
                } catch (e: Throwable) {
                    "<${e.javaClass.simpleName}>"
                }
                val type = field.type.simpleName
                when {
                    value is FileDescriptor -> {
                        out.append("  ${cls.simpleName}.${field.name} ($type) fd{\n")
                        fdFields(value, out)
                        out.append("  }\n")
                    }
                    value is String || value is Number || value is Boolean ->
                        out.append("  ${cls.simpleName}.${field.name} ($type) = $value\n")
                    field.name == "delegate" || field.name == "channel" || field.name == "impl" ->
                        walk(value, "  ${cls.simpleName}.${field.name}", out, depth + 1)
                    else -> out.append("  ${cls.simpleName}.${field.name} ($type)\n")
                }
            }
            cls = cls.superclass
        }
    }

    private fun fdFields(fd: FileDescriptor, out: StringBuilder) {
        for (field in FileDescriptor::class.java.declaredFields) {
            if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
            val value = try {
                field.isAccessible = true
                field.get(fd)
            } catch (e: Throwable) {
                "<${e.javaClass.simpleName}>"
            }
            out.append("    fd.${field.name} (${field.type.simpleName}) = $value\n")
        }
    }
}
