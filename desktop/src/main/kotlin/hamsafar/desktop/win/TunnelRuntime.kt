package hamsafar.desktop.win

import hamsafar.desktop.DesktopSettings
import hamsafar.desktop.DesktopStore
import hamsafar.desktop.Ipv6Policy
import hamsafar.desktop.WindowsPaths
import hamsafar.domain.AppSettings
import hamsafar.domain.Cidr
import hamsafar.domain.DnsMode
import hamsafar.domain.FakeDns
import hamsafar.domain.ProxyProfile
import hamsafar.domain.RouteEntry
import hamsafar.domain.TunnelRoute
import hamsafar.domain.net.HostResolver
import hamsafar.engine.FlowOwnerResolver
import hamsafar.engine.PacketDevice
import hamsafar.engine.RoutingSnapshot
import hamsafar.engine.SocketProtector
import hamsafar.engine.TunnelEngine
import hamsafar.engine.win.JournalEntry
import hamsafar.engine.win.JournalStore
import hamsafar.engine.win.RouteJournal
import hamsafar.engine.win.TunnelSubnet
import java.io.File
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** File-backed [JournalStore]: `%LOCALAPPDATA%\Shahrah\journal.json`, flushed before each apply. */
class FileJournalStore(private val file: File) : JournalStore {
    override fun read(): String? = if (file.isFile) file.readText(Charsets.UTF_8) else null

    override fun write(text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        try {
            java.nio.file.Files.move(
                tmp.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: Exception) {
            if (!tmp.renameTo(file)) {
                file.writeText(text, Charsets.UTF_8)
            }
        }
    }

    override fun clear() {
        file.delete()
    }
}

/** A device that never delivers media packets: system-proxy mode. */
class NullPacketDevice : PacketDevice {
    @Volatile private var closed = false
    override fun read(buf: ByteArray): Int {
        while (!closed) Thread.sleep(50)
        return -1
    }

    override fun write(buf: ByteArray, offset: Int, length: Int) = Unit
    override fun flush() = Unit
    override fun close() {
        closed = true
    }
}

data class WinRuntimeState(
    val mode: TunnelMode,
    val tunnelSubnet: String = "",
    val listenerPort: Int = -1,
    val flows: Int = 0,
    val active: Boolean = false,
    val message: String = ""
)

enum class TunnelMode { OFF, SYSTEM_PROXY, TUN }

/**
 * Owns the Windows data plane lifecycle: journal recovery, Wintun adapter,
 * tunnel subnet, routes, DNS, engine, loopback listener and system proxy.
 *
 * Order on connect (TUN): recover leftovers -> pick free /24 -> create Wintun
 * adapter -> assign host+killer address -> set interface metric -> add /1
 * routes -> IPv6 sink routes (DROP policy) -> pin DNS -> start engine ->
 * (optional forced DNS) -> listener? no (TUN only) -> watchdog.
 * Every mutation is journaled BEFORE it is applied; disconnect runs the
 * journal backwards, so a crash at any point is recoverable next start.
 *
 * System-proxy mode needs no admin rights: a loopback listener (SOCKS5+HTTP
 * sniffed off one port) and the WinINet proxy settings. The engine runs on a
 * [NullPacketDevice]; openUpstream does the routing.
 */
class TunnelRuntime(
    private val store: DesktopStore,
    private val log: (String) -> Unit,
    private val net: WinNetwork = NetshNetwork(),
    private val systemProxy: SystemProxy = SystemProxy()
) {
    private val journal = RouteJournal(FileJournalStore(File(WindowsPaths.localDataDir(), "journal.json")))

    @Volatile private var device: PacketDevice? = null
    @Volatile private var engine: TunnelEngine? = null
    @Volatile private var listener: LocalProxyListener? = null
    @Volatile private var ownerResolver: WindowsFlowOwnerResolver? = null
    @Volatile private var protector: WindowsSocketProtector? = null
    @Volatile private var currentMode: TunnelMode = TunnelMode.OFF

    private val flows = AtomicInteger(0)
    private val lastEngineLogMs = AtomicLong(System.currentTimeMillis())
    private val connected = AtomicBoolean(false)
    private var pick = TunnelSubnet.Pick("", 24, "", "")
    private var ifIndex = -1
    private var adapterName = WintunDevice.ADAPTER_NAME
    private var watchdog: Thread? = null
    @Volatile private var watchStop = false
    private val savedProxy = AtomicReference<WinProxyState?>(null)
    private val savedDns = AtomicReference<List<Pair<String, List<String>>>>(null)

    private fun snapshot(): RoutingSnapshot {
        val d = store.data
        return RoutingSnapshot(
            routes = d.routes,
            proxies = d.proxies.associateBy { it.id },
            globalExclusions = d.globalExclusions,
            settings = d.appSettings,
            ownAddresses = setOf(pick.hostAddress, pick.dnsAddress).filter { it.isNotBlank() }.toSet()
        )
    }

    private fun buildEngine(dev: PacketDevice, upstreamDns: List<String>, dnsAddress: String): TunnelEngine {
        val d = store.data
        val resolver = ownerResolver ?: WindowsFlowOwnerResolver { msg -> log(msg) }.also { ownerResolver = it }
        val prot = protector ?: WindowsSocketProtector({ ifIndex }, log).also { protector = it }
        val protectedResolver = HostResolver(
            servers = upstreamDns,
            protect = { ds: DatagramSocket -> prot.protect(ds) },
            timeoutMs = 1500,
            protectTcp = { s: Socket -> prot.protect(s) },
            systemResolve = { host -> systemLookup(host) }
        )
        return TunnelEngine(
            device = dev,
            fakeDns = FakeDns(ttlMs = d.desktop.fakeDnsTtlSec * 1000L),
            ownerResolver = resolver,
            protector = prot,
            fakeDnsAddress = dnsAddress,
            upstreamDns = upstreamDns,
            resolver = protectedResolver,
            log = { msg -> lastEngineLogMs.set(System.currentTimeMillis()); log(msg) },
            onFlows = { n -> flows.set(n) }
        )
    }

    private fun systemLookup(host: String): List<String> = try {
        InetAddress.getAllByName(host).mapNotNull { addressToString(it) }
    } catch (_: Exception) {
        emptyList()
    }

    private fun addressToString(a: InetAddress): String? = a.hostAddress

    // ------------------------------------------------------------------ TUN

    fun connectTun(): Boolean {
        if (connected.get()) return true
        val d = store.data
        val admin = Elevation.isAdmin()
        log("tun-connect admin=$admin")
        if (!admin) {
            log("tun-blocked reason=not-admin")
            return false
        }
        recoverJournal()
        cleanupStaleAdapter()

        val taken = net.routes().mapNotNull { Cidr.parse(it.prefix) }
        val override = d.desktop.tunnelSubnetOverride.takeIf { it.isNotBlank() }
        pick = TunnelSubnet.pick(taken, override)
        log("subnet network=${pick.network} host=${pick.hostAddress} dns=${pick.dnsAddress}")

        return try {
            val dev = WintunDevice.create(log)
            device = dev
            log("wintun-open done")
            val ifs = net.interfaces()
            val iface = ifs.firstOrNull { it.name.equals(adapterName, ignoreCase = true) }
            if (iface == null) {
                log("tun-fail reason=adapter-not-found adapter=$adapterName seen=${ifs.joinToString(",") { it.name }}")
                dev.close()
                device = null
                return false
            }
            ifIndex = iface.index
            log("iface name=$adapterName idx=$ifIndex luid=${dev.luid}")

            journal.record(
                JournalEntry("ADDRESS", "set ${pick.hostAddress}/${pick.prefix} on $adapterName", undo = mapOf("iface" to adapterName, "op" to "dhcp"))
            )
            val addr = net.setAddress(adapterName, pick.hostAddress, pick.prefix)
            log("address-set ok=${addr.ok} out=${addr.out.trim().take(120)}")
            if (!addr.ok) {
                teardownPartial()
                return false
            }
            net.setInterfaceMetric(adapterName, NetshNetwork.INTERFACE_METRIC)

            for (prefix in listOf("0.0.0.0/1", "128.0.0.0/1")) {
                journal.record(
                    JournalEntry(
                        "ROUTE", "add $prefix via $adapterName",
                        undo = mapOf("op" to "delete", "prefix" to prefix, "if" to ifIndex.toString(), "v6" to "false")
                    )
                )
                val r = net.addRoute(prefix, ifIndex, "0.0.0.0", NetshNetwork.ROUTE_METRIC)
                log("route-add prefix=$prefix ok=${r.ok}")
            }

            if (d.desktop.ipv6Policy == Ipv6Policy.DROP) {
                val v6addr = "fd00:1::1/64"
                journal.record(
                    JournalEntry("ADDRESS", "ipv6 $v6addr on $adapterName", undo = mapOf("iface" to adapterName, "op" to "del-v6", "addr" to v6addr))
                )
                net.addIpv6Address(adapterName, v6addr)
                for (prefix in listOf("::/1", "8000::/1")) {
                    journal.record(
                        JournalEntry(
                            "ROUTE", "add $prefix via $adapterName (ipv6 drop)",
                            undo = mapOf("op" to "delete", "prefix" to prefix, "if" to ifIndex.toString(), "v6" to "true")
                        )
                    )
                    val r = net.addIpv6Route(prefix, ifIndex, NetshNetwork.ROUTE_METRIC)
                    log("route6-add prefix=$prefix ok=${r.ok}")
                }
            }

            journal.record(
                JournalEntry("DNS", "pin $adapterName dns=${pick.dnsAddress}", undo = mapOf("iface" to adapterName, "op" to "dhcp-dns"))
            )
            val dns = net.setDns(adapterName, listOf(pick.dnsAddress))
            log("dns-set iface=$adapterName server=${pick.dnsAddress} ok=${dns.ok}")
            net.flushDns()

            if (d.desktop.forceDnsEverywhere) forceDnsEverywhere(d.desktop, d.appSettings)

            val upstream = upstreamDnsServers(d.appSettings)
            val eng = buildEngine(dev, upstream, pick.dnsAddress)
            engine = eng
            eng.updateSnapshot(snapshot())
            eng.start()
            connected.set(true)
            currentMode = TunnelMode.TUN
            log("engine-start mode=tun")
            startWatchdog()
            true
        } catch (e: Exception) {
            log("tun-fail err=${e.javaClass.simpleName}:${e.message}")
            teardownPartial()
            false
        }
    }

    private fun forceDnsEverywhere(desktop: DesktopSettings, settings: AppSettings) {
        if (desktop.ipv6Policy != Ipv6Policy.DROP) return
        val names = net.adapterNames().filter { it.value != adapterName }.values.toList()
        if (names.isEmpty()) return
        val saved = names.map { n -> n to net.dnsServers(n) }
        savedDns.set(saved)
        journal.record(
            JournalEntry(
                "DNS", "force-dns everywhere=${names.joinToString(",")}",
                undo = mapOf(
                    "op" to "restore-all",
                    "data" to saved.joinToString(";") { (n, servers) -> "${n}=${servers.joinToString(",")}" }
                )
            )
        )
        names.forEach { n ->
            val r = net.setDns(n, listOf(pick.dnsAddress))
            log("dns-set iface=$n ok=${r.ok}")
        }
    }

    /**
     * Upstream resolvers for the engine's own lookups. Same three public
     * resolvers the Android service passes; the host's current resolvers are
     * tried first by HostResolver via systemLookup, so a filtered network
     * still resolves because the OS answer arrives over a protected socket.
     */
    private fun upstreamDnsServers(settings: AppSettings): List<String> =
        listOf("8.8.8.8", "1.1.1.1", "9.9.9.9")

    // ------------------------------------------------------------ SYSTEM PROXY

    fun connectSystemProxy(): Boolean {
        if (connected.get()) return true
        val d = store.data
        recoverJournal()
        pick = TunnelSubnet.Pick("127.0.0.1/32", 32, "127.0.0.1", "127.0.0.1")
        val upstream = upstreamDnsServers(d.appSettings)
        val dev = NullPacketDevice()
        device = dev
        val prot = WindowsSocketProtector({ -1 }, log)
        val resolver = ownerResolver ?: WindowsFlowOwnerResolver { msg -> log(msg) }.also { ownerResolver = it }
        val eng = TunnelEngine(
            device = dev,
            fakeDns = FakeDns(ttlMs = d.desktop.fakeDnsTtlSec * 1000L),
            ownerResolver = resolver,
            protector = prot,
            fakeDnsAddress = "127.0.0.1",
            upstreamDns = upstream,
            resolver = HostResolver(
                servers = upstream,
                protect = { ds -> prot.protect(ds) },
                timeoutMs = 1500,
                protectTcp = { s -> prot.protect(s) },
                systemResolve = { host -> systemLookup(host) }
            ),
            log = { msg -> log(msg) },
            onFlows = { n -> flows.set(n) }
        )
        engine = eng
        eng.updateSnapshot(snapshot())
        eng.start()
        val port = d.desktop.systemProxyPort.coerceIn(1024, 65535)
        val listenerObj = LocalProxyListener(
            port = port,
            engine = eng,
            snapshotProvider = { snapshot() },
            ownerResolver = resolver,
            log = log
        )
        listenerObj.start()
        listener = listenerObj

        // journal + apply system proxy
        val prev = systemProxy.read()
        savedProxy.set(prev)
        journal.record(
            JournalEntry(
                "PROXY", "system-proxy -> 127.0.0.1:$port",
                undo = mapOf(
                    "enable" to prev.enable.toString(),
                    "server" to prev.server,
                    "override" to prev.override,
                    "auto" to prev.autoConfig
                )
            )
        )
        val spec = hamsafar.engine.win.SystemProxySpec(true, "127.0.0.1:$port")
        systemProxy.write(WinProxyState(true, spec.server, WinProxyState.DEFAULT_OVERRIDE, ""))
        log("sysproxy-set prevEnable=${prev.enable} prevServer=${prev.server} server=${spec.server}")

        connected.set(true)
        currentMode = TunnelMode.SYSTEM_PROXY
        log("engine-start mode=system-proxy port=$port")
        return true
    }

    // ------------------------------------------------------------- disconnect

    fun disconnect() {
        if (!connected.get()) return
        connected.set(false)
        currentMode = TunnelMode.OFF
        try {
            engine?.stop()
        } catch (_: Exception) {
        }
        engine = null
        listener?.stop()
        listener = null
        runJournalUndo()
        device?.close()
        device = null
        net.flushDns()
        watchStop = true
        watchdog?.interrupt()
        log("tun-down")
    }

    private fun teardownPartial() {
        runCatching { engine?.stop() }
        engine = null
        runCatching { listener?.stop() }
        listener = null
        runJournalUndo()
        runCatching { device?.close() }
        device = null
        connected.set(false)
        currentMode = TunnelMode.OFF
    }

    private fun runJournalUndo() {
        journal.recover({ entry -> undoEntry(entry) { msg -> log(msg) } }, log)
        journal.clear()
    }

    /** Applies one journal entry backwards. Returns false when it stays for retry. */
    fun undoEntry(entry: JournalEntry, log: (String) -> Unit): Boolean {
        val u = entry.undo
        return when (entry.kind) {
            "ROUTE" -> {
                val prefix = u["prefix"] ?: return true
                val ifIdx = u["if"]?.toIntOrNull() ?: ifIndex
                if (u["v6"] == "true") {
                    val r = net.deleteIpv6Route(prefix, ifIdx)
                    log("route-del6 prefix=$prefix ok=${r.ok}")
                    r.ok
                } else {
                    val r = net.deleteRoute(prefix, ifIdx)
                    log("route-del prefix=$prefix ok=${r.ok}")
                    r.ok
                }
            }
            "ADDRESS" -> {
                val iface = u["iface"] ?: adapterName
                val r = when (u["op"]) {
                    "del-v6" -> net.deleteIpv6Address(iface, u["addr"] ?: "")
                    else -> net.dhcpAddress(iface)
                }
                log("address-undo iface=$iface ok=${r.ok}")
                r.ok
            }
            "DNS" -> {
                when (u["op"]) {
                    "dhcp-dns" -> {
                        val iface = u["iface"] ?: adapterName
                        val r = net.clearDns(iface)
                        log("dns-clear iface=$iface ok=${r.ok}")
                        r.ok
                    }
                    "restore-all" -> {
                        val data = u["data"] ?: ""
                        var ok = true
                        for (part in data.split(";")) {
                            if (part.isBlank()) continue
                            val eq = part.indexOf('=')
                            if (eq < 0) continue
                            val name = part.substring(0, eq)
                            val servers = part.substring(eq + 1).split(",").filter { it.isNotBlank() }
                            val r = if (servers.isEmpty()) net.clearDns(name) else net.setDns(name, servers)
                            log("dns-restore iface=$name ok=${r.ok}")
                            if (!r.ok) ok = false
                        }
                        ok
                    }
                    else -> true
                }
            }
            "PROXY" -> {
                val target = WinProxyState(
                    enable = u["enable"] == "true",
                    server = u["server"] ?: "",
                    override = u["override"] ?: "",
                    autoConfig = u["auto"] ?: ""
                )
                systemProxy.write(target)
                log("sysproxy-restore enable=${target.enable} server=${target.server}")
                true
            }
            "KILL_SWITCH" -> {
                // Kill switch keeps routes on purpose; repair removes them.
                log("killswitch-kept desc=${entry.description}")
                true
            }
            else -> true
        }
    }

    // ---------------------------------------------------------------- repair

    /** Runs journal recovery plus blunt cleanup: proxy reset, own routes/DNS removed. */
    fun repair(): String {
        val recovered = recoverJournal()
        // Blunt cleanup: if a Shahrah interface exists, strip DNS pins and routes.
        val names = net.adapterNames()
        val own = names.values.filter { it.equals(adapterName, ignoreCase = true) }
        for (name in own) {
            net.clearDns(name)
            net.dhcpAddress(name)
        }
        for (prefix in listOf("0.0.0.0/1", "128.0.0.0/1")) {
            for (r in net.routes()) {
                if (r.prefix == prefix && names[r.ifIndex] in own) net.deleteRoute(prefix, r.ifIndex)
            }
        }
        for (prefix in listOf("::/1", "8000::/1")) {
            for ((idx, name) in names) {
                if (name in own) net.deleteIpv6Route(prefix, idx)
            }
        }
        val proxy = systemProxy.read()
        if (proxy.server.contains("127.0.0.1")) {
            systemProxy.write(WinProxyState(false, "", WinProxyState.DEFAULT_OVERRIDE, ""))
        }
        net.flushDns()
        journal.clear()
        val msg = "repair done recovered=$recovered"
        log(msg)
        return msg
    }

    private fun recoverJournal(): Int {
        if (journal.isEmpty()) return 0
        log("journal-recovered entries=${journal.size}")
        val n = journal.recover({ entry -> undoEntry(entry) { msg -> log(msg) } }, log)
        log("journal-recovered-done count=$n")
        return n
    }

    private fun cleanupStaleAdapter() {
        val names = net.adapterNames()
        if (names.values.none { it.equals(adapterName, ignoreCase = true) }) return
        log("stale-adapter found name=$adapterName")
        net.clearDns(adapterName)
        net.dhcpAddress(adapterName)
        net.flushDns()
    }

    // ---------------------------------------------------------------- watchdog

    private fun startWatchdog() {
        watchStop = false
        watchdog = Thread({
            while (!watchStop && connected.get()) {
                Thread.sleep(10_000)
                val idleMs = System.currentTimeMillis() - lastEngineLogMs.get()
                if (idleMs > 180_000) {
                    log("engine-stall idleMs=$idleMs")
                    if (store.data.desktop.killSwitch) {
                        log("killswitch active: routes kept")
                        journal.record(
                            JournalEntry(
                                "KILL_SWITCH", "engine stall; routes kept",
                                undo = mapOf("op" to "repair")
                            )
                        )
                    } else {
                        log("engine-stall disconnecting")
                        disconnect()
                        break
                    }
                }
            }
        }, "shahrah-watchdog").apply { isDaemon = true; start() }
    }

    // ------------------------------------------------------------------ misc

    fun applySnapshot() {
        engine?.updateSnapshot(snapshot())
    }

    fun state(): WinRuntimeState = WinRuntimeState(
        mode = currentMode,
        tunnelSubnet = pick.network,
        listenerPort = if (currentMode == TunnelMode.SYSTEM_PROXY) store.data.desktop.systemProxyPort else -1,
        flows = flows.get(),
        active = connected.get()
    )

    fun isConnected(): Boolean = connected.get()
    fun mode(): TunnelMode = currentMode
    fun currentPick(): TunnelSubnet.Pick = pick
    fun currentIfIndex(): Int = ifIndex
    fun engineLogIdleMs(): Long = System.currentTimeMillis() - lastEngineLogMs.get()

}
