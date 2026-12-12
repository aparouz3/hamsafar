package hamsafar.domain.net

import hamsafar.domain.ProxyProfile
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Proxy refused or failed the tunnel setup; message is user-visible-ish. */
class ProxyDialException(message: String) : IOException(message)

/**
 * Minimal SOCKS5 client (RFC 1928 + RFC 1929 user/pass auth).
 *
 * Only what the app needs: CONNECT to host:port, no BIND, no UDP ASSOCIATE.
 * [host] may be a domain (sent as ATYP_DOMAIN so the proxy resolves it — no
 * DNS leak) or an IP literal (ATYP_IPV4 / ATYP_IPV6).
 *
 * The whole handshake is synchronous over the socket streams; callers do it
 * on a background thread before handing the socket to the relay.
 */
object Socks5 {

    private const val VER = 0x05
    private const val AUTH_NONE = 0x00
    private const val AUTH_USERPASS = 0x02
    private const val AUTH_UNACCEPTABLE = 0xFF
    private const val CMD_CONNECT = 0x01

    const val ATYP_IPV4 = 0x01
    const val ATYP_DOMAIN = 0x03
    const val ATYP_IPV6 = 0x04

    fun handshake(
        input: InputStream,
        output: OutputStream,
        proxy: ProxyProfile,
        host: String,
        port: Int,
        trace: ((stage: String, code: Int) -> Unit)? = null
    ) {
        val useAuth = !proxy.username.isNullOrEmpty()
        trace?.invoke("socks-greeting", -1)
        greeting(output, useAuth)
        readGreetingReply(input, useAuth)
        if (useAuth) {
            trace?.invoke("socks-auth", -1)
            authenticate(input, output, proxy.username.orEmpty(), proxy.password.orEmpty())
        }
        trace?.invoke("socks-connect", -1)
        sendConnect(output, host, port)
        val rep = readConnectReply(input, trace)
        trace?.invoke("socks-reply", rep)
    }

    /** Method-negotiation bytes; user/pass is offered when credentials exist. */
    fun greeting(output: OutputStream, useAuth: Boolean) {
        output.write(byteArrayOf(VER.toByte(), 1, if (useAuth) AUTH_USERPASS.toByte() else AUTH_NONE.toByte()))
        output.flush()
    }

    fun readGreetingReply(input: InputStream, useAuth: Boolean) {
        val ver = readByte(input)
        if (ver != VER) throw ProxyDialException("socks5: bad version $ver in greeting reply")
        val method = readByte(input)
        if (method == AUTH_UNACCEPTABLE) throw ProxyDialException("socks5: proxy rejected all auth methods")
        val expected = if (useAuth) AUTH_USERPASS else AUTH_NONE
        if (method != expected) throw ProxyDialException("socks5: unexpected auth method $method")
    }

    fun authenticate(input: InputStream, output: OutputStream, username: String, password: String) {
        val u = username.toByteArray(Charsets.UTF_8)
        val p = password.toByteArray(Charsets.UTF_8)
        require(u.size in 1..255) { "socks5 username must be 1..255 bytes" }
        require(p.size <= 255) { "socks5 password must be <= 255 bytes" }
        val msg = ByteArray(3 + u.size + p.size)
        msg[0] = 0x01
        msg[1] = u.size.toByte()
        System.arraycopy(u, 0, msg, 2, u.size)
        msg[2 + u.size] = p.size.toByte()
        System.arraycopy(p, 0, msg, 3 + u.size, p.size)
        output.write(msg)
        output.flush()
        val ver = readByte(input)
        val status = readByte(input)
        if (ver != 0x01) throw ProxyDialException("socks5: bad auth version $ver")
        if (status != 0x00) throw ProxyDialException("socks5: authentication failed (status $status)")
    }

    /** Connect request with ATYP chosen from the shape of [host]. */
    fun sendConnect(output: OutputStream, host: String, port: Int) {
        require(port in 1..65535) { "port out of range: $port" }
        val addr: ByteArray
        val atyp: Int
        when {
            isIpv4Literal(host) -> {
                atyp = ATYP_IPV4
                addr = IpPacket.ipv4Bytes(host)
            }
            isIpv6Literal(host) -> {
                atyp = ATYP_IPV6
                addr = ipv6Bytes(host)
            }
            else -> {
                atyp = ATYP_DOMAIN
                addr = host.toByteArray(Charsets.UTF_8)
                require(addr.size in 1..255) { "hostname too long for socks5: $host" }
            }
        }
        val hdr = if (atyp == ATYP_DOMAIN) 4 else 3
        val msg = ByteArray(hdr + 1 + addr.size + 2)
        msg[0] = VER.toByte()
        msg[1] = CMD_CONNECT.toByte()
        msg[2] = 0
        msg[3] = atyp.toByte()
        var i = 4
        if (atyp == ATYP_DOMAIN) {
            msg[i++] = addr.size.toByte()
        }
        System.arraycopy(addr, 0, msg, i, addr.size)
        i += addr.size
        msg[i] = ((port ushr 8) and 0xFF).toByte()
        msg[i + 1] = (port and 0xFF).toByte()
        output.write(msg)
        output.flush()
    }

    /** Reads the CONNECT reply and returns its REP byte (0x00 = success). */
    fun readConnectReply(input: InputStream, trace: ((stage: String, code: Int) -> Unit)? = null): Int {
        val ver = readByte(input)
        if (ver != VER) throw ProxyDialException("socks5: bad version $ver in connect reply")
        val rep = readByte(input)
        trace?.invoke("socks-reply", rep)
        if (rep != 0x00) throw ProxyDialException("socks5: connect failed: ${replyName(rep)}")
        skipByte(input) // RSV
        when (val atyp = readByte(input)) {
            ATYP_IPV4 -> skip(input, 4 + 2)
            ATYP_IPV6 -> skip(input, 16 + 2)
            ATYP_DOMAIN -> skip(input, readByte(input) + 2)
            else -> throw ProxyDialException("socks5: bad address type $atyp in connect reply")
        }
        return rep
    }

    fun replyName(rep: Int): String = when (rep) {
        0x01 -> "general proxy failure"
        0x02 -> "connection not allowed by ruleset"
        0x03 -> "network unreachable"
        0x04 -> "host unreachable"
        0x05 -> "connection refused"
        0x06 -> "TTL expired"
        0x07 -> "command not supported"
        0x08 -> "address type not supported"
        else -> "unknown error $rep"
    }

    fun isIpv4Literal(host: String): Boolean {
        val parts = host.split(".")
        return parts.size == 4 && parts.all { p -> p.isNotEmpty() && p.all { it.isDigit() } && (p.toIntOrNull() ?: 256) in 0..255 }
    }

    fun isIpv6Literal(host: String): Boolean = host.contains(':')

    private fun ipv6Bytes(host: String): ByteArray {
        // java.net.InetAddress parses literals without any DNS lookup.
        val addr = java.net.InetAddress.getByName(host)
        val raw = addr.address
        if (raw.size != 16) throw ProxyDialException("socks5: not an IPv6 literal: $host")
        return raw
    }

    private fun readByte(input: InputStream): Int {
        val b = input.read()
        if (b < 0) throw ProxyDialException("socks5: unexpected EOF from proxy")
        return b
    }

    private fun skipByte(input: InputStream) {
        readByte(input)
    }

    private fun skip(input: InputStream, n: Int) {
        var left = n
        while (left > 0) {
            val got = input.skip(left.toLong())
            if (got <= 0) {
                if (input.read() < 0) throw ProxyDialException("socks5: unexpected EOF from proxy")
                left--
            } else {
                left -= got.toInt()
            }
        }
    }
}
