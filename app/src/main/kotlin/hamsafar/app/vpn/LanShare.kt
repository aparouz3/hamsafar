package hamsafar.app.vpn

import hamsafar.domain.localsocks.LanProxyServer
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * LAN sharing (v0.7.16): status holder for the settings screen plus the
 * small "which interfaces do we bind" probe the service feeds to
 * [LanProxyServer].
 */
object LanShare {

    /** Live server; null while LAN sharing is off. Guarded by this object. */
    @Volatile
    private var server: LanProxyServer? = null

    @Volatile
    private var lastError: String? = null

    fun attach(s: LanProxyServer) {
        server = s
        lastError = null
    }

    fun detach() {
        server = null
    }

    fun isRunning(): Boolean = server?.isRunning() == true

    fun boundPort(): Int = server?.boundPort ?: 0

    fun clients(): List<LanProxyServer.Client> = server?.clientsSnapshot() ?: emptyList()

    fun error(): String? = lastError

    fun noteError(e: Throwable) {
        lastError = e.message ?: e.javaClass.simpleName
    }

    /**
     * One-line status for the settings screen: where to point a friend's
     * device. Null while sharing is off so the row does not appear.
     */
    fun statusText(): String? {
        val srv = server ?: return null
        if (!srv.isRunning()) {
            val err = lastError
            return if (err != null) "LAN sharing failed: $err" else null
        }
        val addrs = addressLabels()
        val port = srv.boundPort
        val target = if (addrs.isEmpty()) "port $port" else addrs.joinToString(", ") { "$it:$port" }
        val n = srv.clientsSnapshot().size
        return "Serving on $target — $n client${if (n == 1) "" else "s"} connected"
    }

    /**
     * Every IPv4 address on the device except loopback: hotspot (usually
     * 192.168.43.1 or 192.168.x.1), Wi-Fi and cellular. These are the
     * addresses the server binds on; loopback stays reserved for the
     * built-in SOCKS5 listener.
     */
    fun bindableAddresses(): List<InetAddress> {
        val out = ArrayList<InetAddress>(4)
        runCatching {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress &&
                        addr.hostAddress != HamsafarVpnService.TUN_ADDRESS
                    ) {
                        out.add(addr)
                    }
                }
            }
        }
        return out.distinct()
    }

    /** Human list for the UI ("192.168.43.1", …). */
    fun addressLabels(): List<String> = bindableAddresses().mapNotNull { it.hostAddress }

    /**
     * The phone's own addresses plus the TUN address: sources the server
     * refuses before any handshake (self-connections would recurse).
     */
    fun ownAddresses(): Set<String> {
        val out = HashSet<String>(8)
        out.add(HamsafarVpnService.TUN_ADDRESS)
        out.add(HamsafarVpnService.FAKE_DNS_ADDRESS)
        runCatching {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                for (addr in nif.inetAddresses) {
                    addr.hostAddress?.let { out.add(it) }
                }
            }
        }
        out.add("127.0.0.1")
        return out
    }
}
