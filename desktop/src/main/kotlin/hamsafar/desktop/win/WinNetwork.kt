package hamsafar.desktop.win

/** One interface as reported by `netsh interface ipv4 show interfaces`. */
data class WinInterface(val index: Int, val name: String, val up: Boolean)

/** One route as reported by `netsh interface ipv4 show route level=normal`. */
data class WinRoute(val prefix: String, val ifIndex: Int, val metric: Int)

/**
 * All route/address/DNS mutations shell out to the documented Windows tools
 * (`netsh`, `ipconfig`). Rationale, recorded in docs/WINDOWS.md: a wrong
 * MIB_IPFORWARD_ROW2 layout in a JNA struct would write garbage into the
 * kernel forwarding table — the single worst failure this product can have.
 * `netsh interface ipv4 add route` is the supported, human-auditable path and
 * its exact command line is journaled so `--repair` can replay the inverse.
 */
interface WinNetwork {
    fun interfaces(): List<WinInterface>
    fun routes(): List<WinRoute>
    fun addRoute(prefix: String, ifIndex: Int, nextHop: String, metric: Int): CmdResult
    fun deleteRoute(prefix: String, ifIndex: Int): CmdResult
    fun setAddress(ifaceName: String, address: String, maskBase: Int): CmdResult
    fun dhcpAddress(ifaceName: String): CmdResult
    fun setInterfaceMetric(ifaceName: String, metric: Int): CmdResult
    fun setDns(ifaceName: String, servers: List<String>): CmdResult
    fun clearDns(ifaceName: String): CmdResult
    /** Currently configured DNS servers of an interface (static first, then DHCP). */
    fun dnsServers(ifaceName: String): List<String>
    fun flushDns(): CmdResult
    fun addIpv6Address(ifaceName: String, addressWithPrefix: String): CmdResult
    fun deleteIpv6Address(ifaceName: String, addressWithPrefix: String): CmdResult
    fun addIpv6Route(prefix: String, ifIndex: Int, metric: Int): CmdResult
    fun deleteIpv6Route(prefix: String, ifIndex: Int): CmdResult
    /** Adapter-index-to-name for logging and for the DNS-vs-router checks. */
    fun adapterNames(): Map<Int, String>
}

class NetshNetwork(private val runner: CommandRunner = ProcessRunner()) : WinNetwork {

    private val netsh get() = ProcessRunner.systemExe("netsh.exe")
    private val ipconfig get() = ProcessRunner.systemExe("ipconfig.exe")

    override fun interfaces(): List<WinInterface> {
        val r = runner.run(netsh, listOf("interface", "ipv4", "show", "interfaces"))
        if (!r.ok) return emptyList()
        return parseInterfaces(r.out)
    }

    override fun routes(): List<WinRoute> {
        val r = runner.run(netsh, listOf("interface", "ipv4", "show", "route", "level=normal"))
        if (!r.ok) return emptyList()
        return parseRoutes(r.out)
    }

    override fun addRoute(prefix: String, ifIndex: Int, nextHop: String, metric: Int): CmdResult =
        runner.run(
            netsh,
            listOf(
                "interface", "ipv4", "add", "route",
                "prefix=$prefix", "interface=$ifIndex", "nexthop=$nextHop", "metric=$metric", "store=active"
            )
        )

    override fun deleteRoute(prefix: String, ifIndex: Int): CmdResult =
        runner.run(
            netsh,
            listOf("interface", "ipv4", "delete", "route", "prefix=$prefix", "interface=$ifIndex", "store=active")
        )

    override fun setAddress(ifaceName: String, address: String, maskBase: Int): CmdResult {
        val mask = maskFromBits(maskBase)
        return runner.run(
            netsh,
            listOf(
                "interface", "ipv4", "set", "address",
                "name=$ifaceName", "source=static", "address=$address", "mask=$mask",
                "gateway=none", "store=active"
            )
        )
    }

    override fun dhcpAddress(ifaceName: String): CmdResult =
        runner.run(
            netsh,
            listOf("interface", "ipv4", "set", "address", "name=$ifaceName", "source=dhcp", "store=active")
        )

    override fun setInterfaceMetric(ifaceName: String, metric: Int): CmdResult =
        runner.run(
            netsh,
            listOf("interface", "ipv4", "set", "interface", "interface=$ifaceName", "metric=$metric", "store=active")
        )

    override fun setDns(ifaceName: String, servers: List<String>): CmdResult {
        var last = CmdResult(0, "")
        servers.forEachIndexed { i, server ->
            val args = mutableListOf(
                "interface", "ipv4", "set", "dnsservers",
                "name=$ifaceName", "source=static", "address=$server"
            )
            if (i > 0) args += "register=primary"
            last = runner.run(netsh, args)
            if (!last.ok) return last
        }
        return last
    }

    override fun clearDns(ifaceName: String): CmdResult =
        runner.run(netsh, listOf("interface", "ipv4", "set", "dnsservers", "name=$ifaceName", "source=dhcp"))

    override fun dnsServers(ifaceName: String): List<String> {
        val r = runner.run(netsh, listOf("interface", "ipv4", "show", "dnsservers", "name=$ifaceName"))
        if (!r.ok) return emptyList()
        return parseDnsServers(r.out)
    }

    override fun flushDns(): CmdResult = runner.run(ipconfig, listOf("/flushdns"))

    override fun addIpv6Address(ifaceName: String, addressWithPrefix: String): CmdResult =
        runner.run(
            netsh,
            listOf("interface", "ipv6", "add", "address", "interface=$ifaceName", "address=$addressWithPrefix", "store=active")
        )

    override fun deleteIpv6Address(ifaceName: String, addressWithPrefix: String): CmdResult =
        runner.run(
            netsh,
            listOf("interface", "ipv6", "delete", "address", "interface=$ifaceName", "address=$addressWithPrefix", "store=active")
        )

    override fun addIpv6Route(prefix: String, ifIndex: Int, metric: Int): CmdResult =
        runner.run(
            netsh,
            listOf("interface", "ipv6", "add", "route", "prefix=$prefix", "interface=$ifIndex", "metric=$metric", "store=active")
        )

    override fun deleteIpv6Route(prefix: String, ifIndex: Int): CmdResult =
        runner.run(
            netsh,
            listOf("interface", "ipv6", "delete", "route", "prefix=$prefix", "interface=$ifIndex", "store=active")
        )

    override fun adapterNames(): Map<Int, String> = interfaces().associate { it.index to it.name }

    companion object {
        private val IFACE_LINE = Regex("""^\s*(\d+)\s+(\d+)\s+(\d+)\s+(connected|disconnected|[\w ]+)\s+(.+)$""")
        /**
         * `netsh interface ipv4 show route level=normal` prints
         * `Publish  Type  Met  Prefix  Idx  Gateway/Interface Name` and then
         * lines such as
         * `           No    Manual  256  0.0.0.0/0  25  192.168.1.1  14`,
         * or with `On-link` in the gateway column. Prefix, interface index and
         * metric are the first two integers after the prefix; everything after
         * the metric is ignored so both layouts parse.
         */
        private val ROUTE_LINE =
            Regex("""^\s*\S+\s+\S+\s+(\d+)\s+(\S+/\d+)\s+(\d+)\s+\S+.*$""")

        fun parseInterfaces(text: String): List<WinInterface> {
            val out = ArrayList<WinInterface>()
            for (line in text.lines()) {
                if (line.isBlank()) continue
                val m = IFACE_LINE.find(line) ?: continue
                val idx = m.groupValues[1].toIntOrNull() ?: continue
                val state = m.groupValues[4].trim().lowercase()
                val name = m.groupValues[5].trim()
                if (name.isBlank()) continue
                out += WinInterface(idx, name, state == "connected")
            }
            return out
        }

        fun parseRoutes(text: String): List<WinRoute> {
            val out = ArrayList<WinRoute>()
            for (line in text.lines()) {
                val m = ROUTE_LINE.find(line) ?: continue
                val metric = m.groupValues[1].toIntOrNull() ?: 0
                val prefix = m.groupValues[2]
                val ifIdx = m.groupValues[3].toIntOrNull() ?: continue
                out += WinRoute(prefix, ifIdx, metric)
            }
            return out
        }

        fun maskFromBits(bits: Int): String {
            val clamped = bits.coerceIn(0, 32)
            val remaining = IntArray(4) { i ->
                val take = (clamped - i * 8).coerceIn(0, 8)
                if (take <= 0) 0 else (0xFF shl (8 - take))
            }
            return remaining.joinToString(".") { (it and 0xFF).toString() }
        }

        fun parseDnsServers(text: String): List<String> {
            val out = ArrayList<String>()
            for (line in text.lines()) {
                val idx = line.indexOf("DNS Servers")
                if (idx < 0) continue
                val after = line.substring(idx + "DNS Servers".length).trimStart(' ', ':')
                val ip = after.trim().split(Regex("\\s+")).firstOrNull() ?: continue
                if (isDottedQuad(ip)) out += ip
            }
            return out
        }

        private fun isDottedQuad(s: String): Boolean {
            val parts = s.split('.')
            return parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
        }

        /** Prefixes a fresh tunnel must not collide with. */
        fun takenPrefixes(routes: List<WinRoute>): List<String> = routes.map { it.prefix }

        /**
         * TUN route metric: lower than a home router's 25 so /1 wins over the
         * physical default route, but never 0 (0 would outrank ICMP redirects
         * and on-link LAN entries in ways the docs do not promise).
         */
        const val ROUTE_METRIC = 5

        /** Interface metric for the Wintun adapter; low so DNS prefers it. */
        const val INTERFACE_METRIC = 5
    }
}
