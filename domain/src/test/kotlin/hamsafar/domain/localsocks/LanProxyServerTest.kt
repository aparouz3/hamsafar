package hamsafar.domain.localsocks

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Base64

/**
 * End-to-end tests over real loopback sockets. The server is bound to
 * 127.0.0.1 (test-only) and the "upstream" dial lands on a local echo
 * server, so handshake + relay are exercised against bytes on a wire.
 */
class LanProxyServerTest {

    private var server: LanProxyServer? = null
    private var upstream: ServerSocket? = null

    @After
    fun tearDown() {
        server?.stop()
        upstream?.close()
        server = null
        upstream = null
    }

    /** Echo server: sends back everything it receives, one connection. */
    private fun startUpstream(recordFirstRequest: ((String) -> Unit)? = null): Int {
        val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        upstream = ss
        Thread({
            runCatching {
                while (true) {
                    val s = ss.accept()
                    Thread({
                        runCatching {
                            val ins = s.getInputStream()
                            val outs = s.getOutputStream()
                            val buf = ByteArray(8192)
                            var first = true
                            while (true) {
                                val r = ins.read(buf)
                                if (r < 0) break
                                if (first) {
                                    first = false
                                    recordFirstRequest?.invoke(String(buf, 0, r, Charsets.ISO_8859_1))
                                }
                                outs.write(buf, 0, r)
                                outs.flush()
                            }
                        }
                        runCatching { s.close() }
                    }).apply { isDaemon = true; start() }
                }
            }
        }).apply { isDaemon = true; start() }
        return ss.localPort
    }

    private fun newServer(
        authUser: String? = null,
        authPassword: String? = null,
        maxConnections: Int = 256,
        idleTimeoutMs: Int = 30_000,
        logs: MutableList<String> = mutableListOf()
    ): Int {
        val srv = LanProxyServer(
            port = 0,
            bindAddresses = listOf(InetAddress.getByName("127.0.0.1")),
            ownAddresses = { emptySet() },
            allowList = LanAllowList(),
            authUser = authUser,
            authPassword = authPassword,
            maxConnections = maxConnections,
            idleTimeoutMs = idleTimeoutMs,
            dial = { _, _, _ ->
                val port = upstream!!.localPort
                Socket().apply {
                    connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 5_000)
                }
            },
            log = { synchronized(logs) { logs.add(it) } },
            selfReason = { null }
        )
        server = srv
        srv.start()
        return srv.boundPort
    }

    private fun client(port: Int): Socket =
        Socket().apply {
            // Generous timeouts: loopback connects are instant, but CI runs
            // this suite on a loaded shared runner and a 5 s connect budget
            // produced spurious SocketTimeoutException failures.
            connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 15_000)
            // No SO_TIMEOUT: reads are bounded by the @Test(timeout) above.
            // A 5 s SO_TIMEOUT turned ordinary CI scheduling stalls into
            // SocketTimeoutException failures.
            soTimeout = 0
            tcpNoDelay = true
        }

    /** Read exactly n bytes (bounded by the @Test(timeout) above). */
    private fun readFully(ins: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = ins.read(buf, off, n - off)
            if (r < 0) fail("EOF at $off/$n")
            off += r
        }
        return buf
    }

    private fun socksGreeting(sock: Socket, methods: ByteArray): Int {
        val outs = sock.getOutputStream()
        outs.write(byteArrayOf(0x05, methods.size.toByte()) + methods)
        outs.flush()
        val reply = readFully(sock.getInputStream(), 2)
        assertEquals(0x05, reply[0].toInt())
        return reply[1].toInt() and 0xFF
    }

    private fun socksConnect(sock: Socket, host: String, port: Int): Int {
        val outs = sock.getOutputStream()
        val hostBytes = host.toByteArray(Charsets.UTF_8)
        val req = byteArrayOf(0x05, 0x01, 0x00, 0x03, hostBytes.size.toByte()) + hostBytes +
            byteArrayOf((port shr 8).toByte(), port.toByte())
        outs.write(req)
        outs.flush()
        val reply = readFully(sock.getInputStream(), 10)
        return reply[1].toInt() and 0xFF
    }

    @Test(timeout = 45_000)
    fun socks5NoAuthConnectRelaysBytes() {
        startUpstream()
        val port = newServer()
        client(port).use { c ->
            assertEquals(0x00, socksGreeting(c, byteArrayOf(0x00)))
            assertEquals(0x00, socksConnect(c, "echo.test", 4455))
            c.getOutputStream().write("ping".toByteArray())
            c.getOutputStream().flush()
            val echo = String(readFully(c.getInputStream(), 4), Charsets.UTF_8)
            assertEquals("ping", echo)
        }
    }

    @Test(timeout = 45_000)
    fun socks5AuthRejectsWrongPassword() {
        startUpstream()
        val logs = mutableListOf<String>()
        val port = newServer(authUser = "shahrah", authPassword = "s3cret", logs = logs)
        client(port).use { c ->
            assertEquals(0x02, socksGreeting(c, byteArrayOf(0x02)))
            val outs = c.getOutputStream()
            val user = "shahrah".toByteArray()
            val pass = "wrong".toByteArray()
            outs.write(byteArrayOf(0x01, user.size.toByte()) + user + byteArrayOf(pass.size.toByte()) + pass)
            outs.flush()
            val reply = readFully(c.getInputStream(), 2)
            assertEquals(1, reply[1].toInt())
        }
        Thread.sleep(150)
        assertTrue(logs.any { it.startsWith("lan-auth-fail") })
    }

    @Test(timeout = 45_000)
    fun socks5AuthAcceptsAndRefusesNoAuthClients() {
        startUpstream()
        val port = newServer(authUser = "u", authPassword = "p")
        client(port).use { c ->
            // Only no-auth offered → method not acceptable (0xFF).
            assertEquals(0xFF, socksGreeting(c, byteArrayOf(0x00)))
        }
        client(port).use { c ->
            assertEquals(0x02, socksGreeting(c, byteArrayOf(0x00, 0x02)))
            val outs = c.getOutputStream()
            outs.write(byteArrayOf(0x01, 1) + "u".toByteArray() + byteArrayOf(1) + "p".toByteArray())
            outs.flush()
            val reply = readFully(c.getInputStream(), 2)
            assertEquals(0, reply[1].toInt())
            assertEquals(0x00, socksConnect(c, "echo.test", 80))
        }
    }

    @Test(timeout = 45_000)
    fun httpConnectTunnels() {
        startUpstream()
        val port = newServer()
        client(port).use { c ->
            val outs = c.getOutputStream()
            outs.write("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n".toByteArray())
            outs.flush()
            val ins = c.getInputStream()
            val head = readUntil(ins, "\r\n\r\n")
            assertTrue(head.startsWith("HTTP/1.1 200"))
            outs.write("hello".toByteArray())
            outs.flush()
            assertEquals("hello", String(readFully(ins, 5), Charsets.UTF_8))
        }
    }

    @Test(timeout = 45_000)
    fun plainHttpIsRewrittenToOriginForm() {
        var firstRequest: String? = null
        startUpstream { firstRequest = it }
        val port = newServer()
        client(port).use { c ->
            val outs = c.getOutputStream()
            outs.write(
                "GET http://neverssl.com/index.html HTTP/1.1\r\nHost: neverssl.com\r\n\r\n".toByteArray()
            )
            outs.flush()
            val ins = c.getInputStream()
            // Read exactly the relayed header block: a fixed byte count was
            // brittle (one header more or less and the read blocks forever).
            val echo = readUntil(ins, "\r\n\r\n")
            assertTrue(echo.startsWith("GET /index.html HTTP/1.1"))
            assertTrue(echo.contains("Host: neverssl.com"))
            assertTrue(!echo.contains("http://neverssl.com"))
        }
        Thread.sleep(150)
        assertTrue(firstRequest != null && firstRequest!!.startsWith("GET /index.html"))
    }

    @Test(timeout = 45_000)
    fun httpRequiresAuthWhenConfigured() {
        startUpstream()
        val port = newServer(authUser = "u", authPassword = "p")
        client(port).use { c ->
            val outs = c.getOutputStream()
            outs.write("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n".toByteArray())
            outs.flush()
            val head = readUntil(c.getInputStream(), "\r\n\r\n")
            assertTrue(head.startsWith("HTTP/1.1 407"))
            assertTrue(head.contains("Proxy-Authenticate: Basic"))
        }
        client(port).use { c ->
            val outs = c.getOutputStream()
            val creds = Base64.getEncoder().encodeToString("u:p".toByteArray())
            outs.write(
                ("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n" +
                    "Proxy-Authorization: Basic $creds\r\n\r\n").toByteArray()
            )
            outs.flush()
            val head = readUntil(c.getInputStream(), "\r\n\r\n")
            assertTrue(head.startsWith("HTTP/1.1 200"))
        }
    }

    @Test(timeout = 45_000)
    fun connectionLimitRefusesExtraClients() {
        startUpstream()
        val logs = mutableListOf<String>()
        val port = newServer(maxConnections = 1, logs = logs)
        val first = client(port)
        socksGreeting(first, byteArrayOf(0x00)) // occupies the single slot
        try {
            client(port).use { second ->
                val r = try {
                    second.getInputStream().read()
                } catch (_: SocketTimeoutException) {
                    -2
                }
                assertEquals(-1, r) // closed without a handshake
            }
        } finally {
            first.close()
        }
        Thread.sleep(150)
        assertTrue(logs.any { it.contains("reason=limit") })
    }

    /**
     * Regression: rejected clients used to decrement the active counter
     * even though they never incremented it, so every rejection lowered
     * `active` and the cap stopped biting after the first refusal — the
     * second flood client was let through while the first still held the
     * only slot.
     */
    @Test(timeout = 45_000)
    fun rejectionsDoNotFreeSlots() {
        startUpstream()
        val port = newServer(maxConnections = 1)
        val holder = client(port)
        try {
            socksGreeting(holder, byteArrayOf(0x00)) // takes the single slot
            repeat(3) {
                client(port).use { rejected ->
                    val r = try {
                        rejected.getInputStream().read()
                    } catch (_: SocketTimeoutException) {
                        -2
                    }
                    assertEquals(-1, r) // still closed: slot is genuinely taken
                }
            }
        } finally {
            holder.close()
        }
        Thread.sleep(150)
        // Once the holder leaves, the freed slot is usable again — proves
        // the counter did not go negative while it was occupied.
        client(port).use { next ->
            assertEquals(0x00, socksGreeting(next, byteArrayOf(0x00)))
        }
    }

    @Test(timeout = 45_000)
    fun idleConnectionIsClosed() {
        startUpstream()
        val port = newServer(idleTimeoutMs = 300)
        client(port).use { c ->
            val r = try {
                c.getInputStream().read()
            } catch (_: SocketTimeoutException) {
                -2
            }
            assertEquals(-1, r)
        }
    }

    /**
     * Regression for the start() ordering bug: the accept threads used to be
     * started while `running` was still false, so a fast thread could skip its
     * loop and every later connection waited forever. Thirty start/connect
     * rounds give the scheduler plenty of chances to hit that window.
     */
    @Test(timeout = 45_000)
    fun serverServesImmediatelyAfterStart() {
        startUpstream()
        repeat(30) {
            val port = newServer()
            client(port).use { c ->
                assertEquals(0x00, socksGreeting(c, byteArrayOf(0x00)))
            }
            server?.stop()
        }
    }

    private fun readUntil(ins: InputStream, terminator: String): String {
        val term = terminator.toByteArray(Charsets.ISO_8859_1)
        val out = java.io.ByteArrayOutputStream()
        var matched = 0
        while (matched < term.size) {
            val b = ins.read()
            if (b < 0) break
            out.write(b)
            matched = if (b == term[matched].toInt()) matched + 1 else 0
        }
        return String(out.toByteArray(), Charsets.ISO_8859_1)
    }
}
