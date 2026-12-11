package hamsafar.domain.localsocks

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Minimal SOCKS5 server (RFC 1928, no auth) bound to loopback.
 *
 * Lets other apps on the phone — or tools reached over adb — point at
 * 127.0.0.1:[port] and have their connections routed by Hamsafar's own
 * route table without going through the TUN interface. [dial] opens the
 * upstream; throwing refuses the connection.
 *
 * Only CONNECT is implemented; BIND and UDP ASSOCIATE are answered with
 * "command not supported" per RFC.
 */
class Socks5Server(
    private val port: Int,
    private val dial: (host: String, port: Int) -> Socket,
    private val log: (String) -> Unit = {}
) {
    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var running = false

    private var acceptor: Thread? = null

    fun start() {
        if (running) return
        val ss = ServerSocket()
        ss.reuseAddress = true
        try {
            ss.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), port))
        } catch (e: Exception) {
            runCatching { ss.close() }
            log("socks5: cannot bind 127.0.0.1:$port: ${e.message}")
            throw e
        }
        server = ss
        running = true
        acceptor = Thread({ acceptLoop(ss) }, "hamsafar-socks-accept").apply {
            isDaemon = true
            start()
        }
        log("socks5 listening on 127.0.0.1:$port")
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
        acceptor?.interrupt()
        acceptor = null
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            val client = try {
                ss.accept()
            } catch (_: Exception) {
                break
            }
            Thread({ handle(client) }, "hamsafar-socks-conn").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handle(client: Socket) {
        try {
            client.tcpNoDelay = true
            val ins = client.getInputStream()
            val outs = client.getOutputStream()

            // Greeting: VER, NMETHODS, METHODS. No-auth only.
            if (ins.read() != VER) return
            val nMethods = ins.read()
            if (nMethods <= 0) return
            val methods = ByteArray(nMethods)
            readFully(ins, methods)
            if (methods.none { (it.toInt() and 0xFF) == AUTH_NONE }) {
                outs.write(byteArrayOf(VER.toByte(), AUTH_NONE_UNACCEPTABLE.toByte()))
                outs.flush()
                return
            }
            outs.write(byteArrayOf(VER.toByte(), AUTH_NONE.toByte()))
            outs.flush()

            // Request: VER, CMD, RSV, ATYP, ADDR, PORT.
            if (ins.read() != VER) return
            val cmd = ins.read()
            ins.read() // RSV
            val host = when (val atyp = ins.read()) {
                ATYP_IPV4 -> {
                    val b = ByteArray(4)
                    readFully(ins, b)
                    InetAddress.getByAddress(b).hostAddress
                }
                ATYP_DOMAIN -> {
                    val len = ins.read()
                    if (len <= 0) return
                    val b = ByteArray(len)
                    readFully(ins, b)
                    String(b, Charsets.UTF_8)
                }
                ATYP_IPV6 -> {
                    val b = ByteArray(16)
                    readFully(ins, b)
                    InetAddress.getByAddress(b).hostAddress
                }
                else -> {
                    log("socks5: bad ATYP $atyp")
                    return
                }
            }
            val hi = ins.read()
            val lo = ins.read()
            if (hi < 0 || lo < 0) return
            val dstPort = (hi shl 8) or lo

            if (cmd != CMD_CONNECT) {
                reply(outs, REP_COMMAND_UNSUPPORTED)
                return
            }

            val upstream = try {
                dial(host, dstPort)
            } catch (e: Exception) {
                log("socks5: dial $host:$dstPort failed: ${e.message}")
                reply(outs, REP_HOST_UNREACHABLE)
                return
            }
            reply(outs, REP_SUCCESS)
            relay(client, upstream)
        } catch (_: Exception) {
            // Client vanished mid-handshake; nothing to report.
        } finally {
            runCatching { client.close() }
        }
    }

    private fun relay(client: Socket, upstream: Socket) {
        val pump = Thread({
            runCatching { upstream.getInputStream().copyTo(client.getOutputStream()) }
            runCatching { client.shutdownOutput() }
            runCatching { upstream.close() }
        }, "hamsafar-socks-up").apply {
            isDaemon = true
            start()
        }
        runCatching { client.getInputStream().copyTo(upstream.getOutputStream()) }
        runCatching { upstream.shutdownOutput() }
        pump.join(1000)
        runCatching { upstream.close() }
    }

    private fun reply(outs: OutputStream, rep: Int) {
        // BND.ADDR is a don't-care 0.0.0.0:0.
        outs.write(byteArrayOf(VER.toByte(), rep.toByte(), 0, ATYP_IPV4.toByte(), 0, 0, 0, 0, 0, 0))
        outs.flush()
    }

    private fun readFully(ins: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val r = ins.read(buf, off, buf.size - off)
            if (r < 0) throw java.io.EOFException()
            off += r
        }
    }

    companion object {
        const val DEFAULT_PORT = 10800

        private const val VER = 0x05
        private const val AUTH_NONE = 0x00
        private const val AUTH_NONE_UNACCEPTABLE = 0xFF
        private const val CMD_CONNECT = 0x01
        private const val ATYP_IPV4 = 0x01
        private const val ATYP_DOMAIN = 0x03
        private const val ATYP_IPV6 = 0x04
        private const val REP_SUCCESS = 0x00
        private const val REP_HOST_UNREACHABLE = 0x04
        private const val REP_COMMAND_UNSUPPORTED = 0x07
    }
}
