package hamsafar.app.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import hamsafar.app.MainActivity
import hamsafar.domain.AppSettings
import hamsafar.domain.FlowInfo
import hamsafar.domain.localsocks.LanAllowList
import hamsafar.domain.localsocks.LanClientsApp
import hamsafar.domain.localsocks.LanProxyServer
import hamsafar.domain.localsocks.Socks5Server
import hamsafar.domain.net.HostResolver
import hamsafar.engine.RoutingSnapshot
import hamsafar.engine.TunnelEngine
import hamsafar.engine.TunnelLog
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Owns the single Android VPN slot. Establishes the TUN interface, feeds
 * it to [TunnelEngine], and keeps [RoutingSnapshot]s flowing from the
 * repositories into the engine.
 *
 * [onRevoke] is the only correct teardown hook: the system calls it when
 * the user revokes permission or another VPN takes the slot.
 */
class HamsafarVpnService : VpnService() {

    companion object {
        private const val CHANNEL_ID = "vpn_status"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_START = "hamsafar.app.vpn.START"
        private const val ACTION_STOP = "hamsafar.app.vpn.STOP"

        // Documentation range 192.0.2.0/24 (RFC 5737, TEST-NET-1) on purpose:
        // v0.7.13 used 172.19.0.x, which sits inside the LAN-bypass entry
        // 172.16.0.0/12, so the engine's own addresses kept matching a
        // "global-exclusion: lan" rule and depended on the DNS fast path.
        // 192.0.2.0/24 is covered by no LAN-bypass entry, by no RFC 1918
        // range, and is disjoint from the fake-IP pool 198.18.0.0/15.
        const val TUN_ADDRESS = "192.0.2.1"
        const val FAKE_DNS_ADDRESS = "192.0.2.2"
        const val UPSTREAM_DNS = "8.8.8.8"
        const val UPSTREAM_DNS_FALLBACK = "1.1.1.1"
        const val UPSTREAM_DNS_TERTIARY = "9.9.9.9"

        /**
         * DNS-over-HTTPS last resorts, dialed by raw IP so no bootstrap DNS
         * is needed (RFC 8484). Tried only after every UDP resolver failed.
         */
        val DOH_ENDPOINTS: List<String> = listOf(
            "https://1.1.1.1/dns-query",
            "https://8.8.8.8/dns-query"
        )

        /** Loopback SOCKS5 port for apps that bypass the TUN path. */
        const val LOCAL_PROXY_PORT = hamsafar.domain.AppSettings.DEFAULT_LOCAL_PROXY_PORT

        fun startIntent(context: Context): Intent =
            Intent(context, HamsafarVpnService::class.java).setAction(ACTION_START)

        fun stopIntent(context: Context): Intent =
            Intent(context, HamsafarVpnService::class.java).setAction(ACTION_STOP)

        /**
         * Live instance, so UI code (ping) can protect its sockets against
         * the tunnel. Null while the VPN is off, which is fine: nothing to
         * protect then.
         */
        @Volatile
        var active: HamsafarVpnService? = null
            private set
    }

    override fun onCreate() {
        active = this
        super.onCreate()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var engine: TunnelEngine? = null
    private var tunFd: ParcelFileDescriptor? = null
    private var socksServer: Socks5Server? = null
    private var socksPort: Int = -1

    /** LAN-sharing listener (v0.7.16); null while the feature is off. */
    private var lanServer: LanProxyServer? = null
    private var lanConfigKey: String? = null
    private var lanWatchJob: kotlinx.coroutines.Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private lateinit var cm: ConnectivityManager

    /** Real-DNS resolver used by everything the app dials itself. */
    @Volatile
    var resolver: HostResolver? = null
        private set
    @Volatile
    private var currentSnapshot: RoutingSnapshot = RoutingSnapshot.empty()

    fun snapshot(): RoutingSnapshot = currentSnapshot

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdown()
                stopSelf()
                return START_NOT_STICKY
            }

            else -> {
                VpnStatus.set(VpnStatus.State.STARTING)
                scope.launch {
                    try {
                        startTunnel()
                        VpnStatus.markStarted()
                        ShahrahTileService.requestSync(this@HamsafarVpnService)
                    } catch (t: Throwable) {
                        VpnStatus.set(VpnStatus.State.ERROR, t.message)
                        ShahrahTileService.requestSync(this@HamsafarVpnService)
                        stopSelf()
                    }
                }
                return START_STICKY
            }
        }
    }

    override fun onRevoke() {
        shutdown()
        stopSelf()
    }

    override fun onDestroy() {
        if (active === this) active = null
        shutdown()
        scope.cancel()
        super.onDestroy()
    }

    private fun startTunnel() {
        // Foreground first: startService() explicitly, but the platform
        // still expects the notification promptly after work begins.
        startForegroundWithNotification()

        val app = applicationContext as hamsafar.app.HamsafarApp
        val container = app.container

        // Apps excluded from the whole tunnel never enter the TUN at all:
        // cheaper than routing them, and required for the app to keep working
        // while its own traffic must bypass the tunnel.
        val excludedApps = runCatching {
            kotlinx.coroutines.runBlocking {
                container.globalExclusions.current()
                    .filter { it.enabled && it.isAppOnly }
                    .flatMap { it.apps }
                    .toSet() + container.proxies.current()
                    .mapNotNull { it.providerApp?.takeIf(String::isNotBlank) }
            }
        }.getOrDefault(emptySet())

        val builder = Builder()
            .setSession("Shahrah")
            .setMtu(TunnelEngine.MTU)
            .addAddress(TUN_ADDRESS, 24)
            .addRoute("0.0.0.0", 0)
            // Block the IPv6 leak: without a v6 route, v6 DNS/QUIC bypasses the
            // tunnel entirely and apps learn ISP-filtered addresses. The ULA
            // address + fake DNS server here pull v6 DNS/AAAA into the TUN,
            // where IpPacket drops non-IPv4 packets, so apps fall back to the
            // fake-IPv4 answers instead of hanging on filtered v6. No v6 DNS
            // server is advertised: the data plane is IPv4-only, so DNS stays
            // on FAKE_DNS_ADDRESS and never leaves as unroutable v6.
            .addAddress("fd00:1::1", 64)
            .addRoute("::", 0)
            .addDnsServer(FAKE_DNS_ADDRESS)
            .addDisallowedApplication(packageName)
        excludedApps.forEach { pkg ->
            runCatching { builder.addDisallowedApplication(pkg) }
        }
        val fd = builder
            .setBlocking(true)
            .establish() ?: throw IllegalStateException("VpnService.Builder.establish() returned null (permission?)")

        tunFd = fd

        val source = RoutingSnapshotSource(container.routes, container.proxies, container.globalExclusions, container.settings)
        scope.launch {
            var previous: RoutingSnapshot? = null
            source.observe().collect { snap ->
                currentSnapshot = snap
                engine?.updateSnapshot(snap)
                runCatching { reconcileLocalProxy(snap.settings) }
                runCatching { reconcileLan(snap.settings) }
                val prev = previous
                previous = snap
                // The v0.7.4 log could not tell which DNS mode was live:
                // settings changed after startup were never logged. Log them.
                if (prev == null || prev.settings.dnsMode != snap.settings.dnsMode ||
                    prev.settings.lanBypass != snap.settings.lanBypass ||
                    prev.settings.blockQuic != snap.settings.blockQuic ||
                    prev.settings.suspectSinkholeCidrs != snap.settings.suspectSinkholeCidrs ||
                    prev.settings.poisonedDnsFallback != snap.settings.poisonedDnsFallback
                ) {
                    tunnelLog(
                        "settings: dnsMode=${snap.settings.dnsMode} lanBypass=${snap.settings.lanBypass}" +
                            " blockQuic=${snap.settings.blockQuic}" +
                            " poisonFallback=${snap.settings.poisonedDnsFallback}" +
                            " sinkhole=${snap.settings.suspectSinkholeCidrs}"
                    )
                }
            }
        }

        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        this.cm = cm
        val uidLookup: (FlowInfo.Protocol, String, Int, String, Int) -> Int = { proto, srcIp, srcPort, dstIp, dstPort ->
            lookupUid(cm, proto, srcIp, srcPort, dstIp, dstPort)
        }
        val pkgLookup: (Int) -> String? = { uid ->
            try {
                packageManager.getPackagesForUid(uid)?.firstOrNull()
            } catch (_: Exception) {
                null
            }
        }

        val hostResolver = HostResolver(
            servers = listOf(UPSTREAM_DNS, UPSTREAM_DNS_FALLBACK, UPSTREAM_DNS_TERTIARY),
            protect = { s -> protect(s) },
            // Network resolvers first: on filtered networks the hardcoded
            // public ones are unreachable and everything would time out.
            dynamicServers = { currentDnsServers(cm) },
            dohEndpoints = DOH_ENDPOINTS,
            protectTcp = { s -> protect(s) },
            timeoutMs = 1500,
            log = { msg -> tunnelLog(msg) }
        )
        resolver = hostResolver
        tunnelLog("dns servers: " + (runCatching { currentDnsServers(cm) }.getOrDefault(emptyList())
            .joinToString(",") { it.address.hostAddress ?: "?" }))

        val eng = TunnelEngine(
            device = FdPacketDevice(
                input = FileInputStream(fd.fileDescriptor),
                output = FileOutputStream(fd.fileDescriptor)
            ),
            fakeDns = FakeDnsHolder.instance,
            ownerResolver = AndroidFlowOwnerResolver(uidLookup, pkgLookup),
            protector = VpnServiceSocketProtector(this),
            fakeDnsAddress = FAKE_DNS_ADDRESS,
            upstreamDns = listOf(UPSTREAM_DNS, UPSTREAM_DNS_FALLBACK),
            resolver = hostResolver,
            log = { msg -> tunnelLog(msg) },
            onFlows = { count -> VpnStatus.setFlows(count) }
        )
        eng.updateSnapshot(currentSnapshot)
        val localPort = currentSnapshot.settings.effectiveLocalProxyPort()
        engine = eng
        eng.start()
        val dnsMode = currentSnapshot.settings.dnsMode
        tunnelLog(
            "tunnel up: $TUN_ADDRESS, fake dns $FAKE_DNS_ADDRESS, dns mode=$dnsMode," +
                " blockQuic=${currentSnapshot.settings.blockQuic}," +
                " sinkhole=${currentSnapshot.settings.suspectSinkholeCidrs}," +
                " socks 127.0.0.1:$localPort"
        )

        // Local SOCKS5+HTTP: other apps point at 127.0.0.1:<settings port>
        // and get the same route table without the TUN path. Best effort — a
        // busy port must not take the whole VPN down.
        reconcileLocalProxy(currentSnapshot.settings)

        registerNetworkCallback()
    }

    // ------------------------------------------------------------ LAN sharing

    /**
     * Starts, stops or restarts the LAN listener to match [settings].
     * Runs on every settings emission, so toggling "Share over LAN",
     * changing the port or rotating the password applies without a VPN
     * restart. The config key keeps a no-op emission from rebuilding.
     */
    private fun reconcileLocalProxy(settings: AppSettings) {
        val eng = engine ?: return
        val port = settings.effectiveLocalProxyPort()
        if (port == socksPort && socksServer?.isRunning() == true) return
        runCatching { socksServer?.stop() }
        socksServer = null
        socksPort = -1
        val srv = Socks5Server(
            port = port,
            dial = { host, dstPort -> eng.openUpstream(host, dstPort) },
            log = { msg -> tunnelLog(msg) }
        )
        runCatching { srv.start() }
            .onSuccess {
                socksServer = srv
                socksPort = port
            }
            .onFailure { e ->
                tunnelLog("local-proxy-fail port=$port err=${e.message}")
            }
    }

    private fun reconcileLan(settings: AppSettings) {
        val eng = engine ?: return
        if (!settings.lanShare) {
            lanWatchJob?.cancel()
            lanWatchJob = null
            if (lanServer != null) {
                lanServer?.stop()
                lanServer = null
                lanConfigKey = null
                LanShare.detach()
                tunnelLog("lan-down reason=disabled")
            }
            return
        }
        // LAN shares the loopback listener's port (LAN binds only
        // non-loopback interfaces), so the local proxy port is part of
        // the config key: changing it must rebuild this listener too.
        val key = listOf(
            settings.effectiveLocalProxyPort(), settings.lanAuthActive(), settings.lanUsername,
            settings.lanPassword,
            settings.effectiveLanMaxConnections(), settings.lanIdleTimeoutSec
        ).joinToString("|")
        if (key == lanConfigKey && lanServer?.isRunning() == true) return

        lanServer?.stop()
        LanShare.detach()
        val idleSec = settings.lanIdleTimeoutSec.coerceIn(30, 7200)
        val srv = LanProxyServer(
            port = settings.effectiveLocalProxyPort(),
            bindAddresses = LanShare.bindableAddresses(),
            ownAddresses = { LanShare.ownAddresses() },
            allowList = LanAllowList(),
            authUser = if (settings.lanAuthActive()) settings.lanUsername else null,
            authPassword = if (settings.lanAuthActive()) settings.lanPassword else null,
            maxConnections = settings.effectiveLanMaxConnections(),
            idleTimeoutMs = idleSec * 1000,
            dial = { host, port, clientIp ->
                eng.openUpstream(host, port, packageName = LanClientsApp.PACKAGE)
            },
            log = { msg -> tunnelLog(msg) }
        )
        try {
            srv.start()
            if (!srv.isRunning()) {
                LanShare.noteError(IllegalStateException("no bindable interface"))
                tunnelLog("lan-down reason=no-interface")
                return
            }
            lanServer = srv
            lanConfigKey = key
            LanShare.attach(srv)
            tunnelLog(
                "lan-up port=${srv.boundPort} addrs=${LanShare.addressLabels().joinToString(",")}" +
                    " auth=${settings.lanAuthActive()} privateOnly=true"
            )
            startLanWatch(srv)
        } catch (e: Exception) {
            LanShare.noteError(e)
            tunnelLog("lan-down reason=${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * Wi-Fi↔hotspot switches change the bindable addresses (and port
     * availability). Rebinding on the default-network callback keeps the
     * listener reachable without a VPN restart.
     */
    /**
     * Hotspot / USB-tethering interfaces do not trigger ConnectivityManager's
     * default-network callback, so poll bindable IPv4 addresses lightly while
     * LAN sharing is on and rebind whenever the set changes.
     */
    private fun startLanWatch(srv: LanProxyServer) {
        lanWatchJob?.cancel()
        var lastSet = LanShare.bindableAddresses().mapNotNull { it.hostAddress }.toSet()
        lanWatchJob = scope.launch {
            while (true) {
                kotlinx.coroutines.delay(5_000)
                if (!srv.isRunning()) break
                val now = LanShare.bindableAddresses()
                val nowSet = now.mapNotNull { it.hostAddress }.toSet()
                if (nowSet != lastSet) {
                    lastSet = nowSet
                    runCatching {
                        srv.rebind(now)
                        tunnelLog("lan-rebind addrs=${nowSet.joinToString(",")}")
                    }.onFailure { tunnelLog("lan-rebind-fail ${it.message}") }
                }
            }
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                val srv = lanServer ?: return
                runCatching {
                    srv.rebind(LanShare.bindableAddresses())
                    tunnelLog("lan-rebind addrs=${LanShare.addressLabels().joinToString(",")}")
                }.onFailure { tunnelLog("lan-rebind-fail ${it.message}") }
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(cb) }
            .onSuccess { networkCallback = cb }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    /** Logcat for debugging now, ring buffer for the Settings screen later. */
    private fun tunnelLog(msg: String) {
        android.util.Log.d("HamsafarVpn", msg)
        TunnelLog.add(msg)
    }

    /**
     * The resolvers of the network we are actually sitting on. Queried on
     * every lookup (via the resolver's lambda) so a Wi-Fi↔cellular switch
     * swaps them without restarting the VPN.
     */
    private fun currentDnsServers(cm: ConnectivityManager): List<InetSocketAddress> {
        val out = ArrayList<InetSocketAddress>(4)
        try {
            val lp = cm.getLinkProperties(cm.activeNetwork) ?: return out
            for (addr in lp.dnsServers) {
                if (addr.isAnyLocalAddress || addr.isMulticastAddress || addr.isLinkLocalAddress) continue
                if (HostResolver.isFakeIp(addr.hostAddress ?: "")) continue
                out.add(InetSocketAddress(addr, 53))
            }
        } catch (_: Exception) {
            // No active network or no permission — the static list remains.
        }
        return out
    }

    private fun startForegroundWithNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "VPN status", NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        // Disconnect straight from the notification shade: no need to open
        // the app. Same ACTION_STOP the in-app button sends.
        val stopIntent = PendingIntent.getService(
            this, 1,
            stopIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(hamsafar.app.R.drawable.ic_vpn_notification)
            .setContentTitle(getString(hamsafar.app.R.string.vpn_notification_title, getString(hamsafar.app.R.string.app_name)))
            .setContentText(getString(hamsafar.app.R.string.vpn_notification_text))
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(hamsafar.app.R.string.vpn_disconnect),
                stopIntent
            )
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun shutdown() {
        VpnStatus.set(VpnStatus.State.STOPPING)
        unregisterNetworkCallback()
        lanWatchJob?.cancel()
        lanWatchJob = null
        runCatching { lanServer?.stop() }
        lanServer = null
        lanConfigKey = null
        LanShare.detach()
        runCatching { socksServer?.stop() }
        socksServer = null
        socksPort = -1
        try {
            engine?.stop()
        } catch (_: Exception) {
        }
        engine = null
        resolver = null
        try {
            tunFd?.close()
        } catch (_: IOException) {
        }
        tunFd = null
        FakeDnsHolder.clear()
        VpnStatus.reset()
        ShahrahTileService.requestSync(this)
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
    }

    /**
     * API 29+: `ConnectivityManager.getConnectionOwnerUid` attributes a
     * socket address to the owning UID without `QUERY_ALL_PACKAGES`.
     * Older devices return -1 (unknown); per-app routes simply won't match
     * there, which is documented rather than faked.
     */
    private fun lookupUid(
        cm: ConnectivityManager,
        proto: FlowInfo.Protocol,
        srcIp: String,
        srcPort: Int,
        dstIp: String,
        dstPort: Int
    ): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1
        return try {
            val ipProto = when (proto) {
                FlowInfo.Protocol.TCP -> android.system.OsConstants.IPPROTO_TCP
                FlowInfo.Protocol.UDP -> android.system.OsConstants.IPPROTO_UDP
            }
            cm.getConnectionOwnerUid(
                ipProto,
                InetSocketAddress(android.net.InetAddresses.parseNumericAddress(srcIp), srcPort),
                InetSocketAddress(android.net.InetAddresses.parseNumericAddress(dstIp), dstPort)
            )
        } catch (_: Exception) {
            -1
        }
    }
}
