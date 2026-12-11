package hamsafar.domain.localsocks

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import org.junit.Assert.assertEquals
import org.junit.Test

class Socks5ServerTest {

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private class Echo : AutoCloseable {
        val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val port: Int get() = server.localPort

        init {
            Thread {
                while (!server.isClosed) {
                    val c = try { server.accept() } catch (_: Exception) { return@Thread }
                    Thread {
                        c.use {
                            val buf = ByteArray(4096)
                            val ins = it.getInputStream()
                            val outs = it.getOutputStream()
                            while (true) {
                                val n = ins.read(buf)
                                if (n < 0) break
                                outs.write(buf, 0, n)
                            }
                        }
                    }.apply { isDaemon = true }.start()
                }
            }.apply { isDaemon = true }.start()
        }

        override fun close() = server.close()
    }

    private fun readFully(ins: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = ins.read(b, off, n - off)
            if (r < 0) error("eof")
            off += r
        }
        return b
    }

    /** Full SOCKS5 CONNECT against a domain; returns the socket past the reply. */
    private fun connect(port: Int, host: String, dst: Int): Pair<Socket, InputStream> {
        val s = Socket(InetAddress.getLoopbackAddress(), port)
        s.soTimeout = 5000
        val ins: InputStream = s.getInputStream()
        val outs: OutputStream = s.getOutputStream()
        outs.write(byteArrayOf(5, 1, 0))
        outs.flush()
        assertEquals(listOf(5, 0), readFully(ins, 2).map { it.toInt() and 0xFF })
        val h = host.toByteArray(Charsets.UTF_8)
        outs.write(
            byteArrayOf(5, 1, 0, 3, h.size.toByte()) + h +
                byteArrayOf((dst ushr 8).toByte(), dst.toByte())
        )
        outs.flush()
        return s to ins
    }

    @Test
    fun tunnelsBytesToDialedHost() {
        Echo().use { echo ->
            val port = freePort()
            val server = Socks5Server(
                port = port,
                dial = { host, dstPort ->
                    assertEquals("example.com", host)
                    assertEquals(echo.port, dstPort)
                    Socket(InetAddress.getLoopbackAddress(), echo.port)
                }
            )
            server.start()
            try {
                val (s, ins) = connect(port, "example.com", echo.port)
                s.use {
                    val rep = readFully(ins, 10)
                    assertEquals(0, rep[1].toInt() and 0xFF)
                    it.getOutputStream().write("ping".toByteArray())
                    it.getOutputStream().flush()
                    assertEquals("ping", String(readFully(ins, 4)))
                }
            } finally {
                server.stop()
            }
        }
    }

    @Test
    fun refusedDialReportsHostUnreachable() {
        val port = freePort()
        val server = Socks5Server(port = port, dial = { _, _ -> throw java.io.IOException("blocked by route") })
        server.start()
        try {
            val (s, ins) = connect(port, "blocked.example", 443)
            s.use { assertEquals(0x04, readFully(ins, 10)[1].toInt() and 0xFF) }
        } finally {
            server.stop()
        }
    }

    @Test
    fun nonConnectCommandIsRefused() {
        val port = freePort()
        val server = Socks5Server(port = port, dial = { _, _ -> error("must not dial") })
        server.start()
        try {
            Socket(InetAddress.getLoopbackAddress(), port).use {
                it.soTimeout = 5000
                val ins = it.getInputStream()
                val outs = it.getOutputStream()
                outs.write(byteArrayOf(5, 1, 0))
                outs.flush()
                readFully(ins, 2)
                outs.write(byteArrayOf(5, 3, 0, 1, 1, 2, 3, 4, 0, 80))
                outs.flush()
                assertEquals(0x07, readFully(ins, 10)[1].toInt() and 0xFF)
            }
        } finally {
            server.stop()
        }
    }
}
