package hamsafar.desktop

import hamsafar.desktop.win.ProcessRunner
import hamsafar.desktop.win.SystemProxy
import hamsafar.desktop.win.TunnelRuntime
import hamsafar.desktop.win.WinNetwork
import hamsafar.desktop.win.WinProxyState
import hamsafar.desktop.win.WintunDevice
import hamsafar.desktop.win.NetshNetwork
import hamsafar.desktop.win.Elevation
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * `--selftest`: the only automated evidence available from a machine we
 * cannot run Windows on. Every check prints PASS/FAIL with detail and never
 * throws; a failure is data, not a crash.
 */
class SelfTest(
    private val store: DesktopStore,
    private val net: WinNetwork = NetshNetwork(),
    private val proxy: SystemProxy = SystemProxy()
) {
    data class Check(val name: String, val pass: Boolean, val detail: String)

    fun run(): List<Check> {
        val out = ArrayList<Check>()

        out += check("os") {
            val name = System.getProperty("os.name") + " " + System.getProperty("os.version")
            val isWin = name.lowercase().contains("win")
            Check("os", isWin, name)
        }
        out += check("elevation") {
            val admin = Elevation.isAdmin()
            Check("elevation", true, "admin=$admin (TUN needs true, system-proxy works with false)")
        }
        out += check("wintun-dll") {
            val st = WintunDevice.dllState()
            val detail = buildString {
                append("dll=")
                append(st.dllPath ?: "not next to the exe (PATH fallback)")
                append(" driver=")
                append(st.driverVersion ?: "not running yet (version is 0 until the first adapter)")
                if (st.error != null) append(" error=").append(st.error)
            }
            // A loadable DLL is what Connect needs; version 0 before the first
            // adapter is expected, so it is not a failure.
            Check("wintun-dll", st.error == null && (st.dllPath != null || st.driverVersion != null), detail)
        }
        out += check("interfaces") {
            val ifs = net.interfaces()
            Check("interfaces", ifs.isNotEmpty(), ifs.joinToString(", ") { "${it.index}:${it.name}:${if(it.up) "up" else "down"}" })
        }
        out += check("routes") {
            val routes = net.routes()
            val sample = routes.take(3).joinToString(" ") { "${it.prefix}@${it.ifIndex}m${it.metric}" }
            Check("routes", routes.isNotEmpty(), "count=${routes.size} sample=$sample")
        }
        out += check("tunnel-subnet") {
            val pick = hamsafar.engine.win.TunnelSubnet.pick(
                net.routes().mapNotNull { hamsafar.domain.Cidr.parse(it.prefix) },
                store.data.desktop.tunnelSubnetOverride.takeIf { it.isNotBlank() }
            )
            Check("tunnel-subnet", pick.hostAddress.isNotBlank(), "network=${pick.network} host=${pick.hostAddress} dns=${pick.dnsAddress}")
        }
        out += check("dns-config") {
            val servers = net.dnsServers(net.interfaces().firstOrNull { it.up }?.name ?: "")
            Check("dns-config", true, "first-up iface servers=${servers.joinToString(",")}")
        }
        out += check("dns-leak-probe") {
            val resolver = java.net.InetAddress.getByName("example.com")
            Check("dns-leak-probe", true, "example.com resolved to ${resolver.hostAddress}")
        }
        out += check("system-proxy") {
            val state: WinProxyState = proxy.read()
            Check("system-proxy", true, "enabled=${state.enable} server=${state.server} auto=${state.autoConfig}")
        }
        out += check("protected-socket") {
            // Without a running tunnel this only proves the option call works.
            // Loopback (index 1) rejects IP_UNICAST_IF; use a real adapter.
            val idx = net.interfaces().firstOrNull { it.up && it.index > 1 }?.index ?: -1
            if (idx <= 0) {
                Check("protected-socket", false, "no up interface")
            } else {
                Socket().use { socket ->
                    socket.bind(InetSocketAddress(0))
                    val logs = ArrayList<String>()
                    val ok = hamsafar.desktop.win.WindowsSocketProtector({ idx }, { logs += it }).protect(socket)
                    Check(
                        "protected-socket", ok,
                        "if=$idx ok=$ok ${logs.joinToString("; ")}"
                    )
                }
            }
        }
        out += check("process-lookup") {
            val resolver = hamsafar.desktop.win.WindowsFlowOwnerResolver()
            // Our own listener: the lookup needs a live local flow, and in CI
            // nothing else is guaranteed to listen on a known port.
            java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { listener ->
            val s = Socket()
            s.use {
                it.connect(InetSocketAddress("127.0.0.1", listener.localPort), 800)
                val owner = resolver.resolve(
                    hamsafar.domain.FlowInfo.Protocol.TCP,
                    "127.0.0.1", it.localPort, "127.0.0.1", it.port
                )
                Check(
                    "process-lookup", owner.appId != null,
                    "self flow owner appId=${owner.appId ?: "unknown"} ${resolver.diagnostics()}"
                )
            }
            }
        }
        out += check("journal") {
            val f = File(WindowsPaths.localDataDir(), "journal.json")
            Check("journal", true, if (f.isFile) "pending entries: ${f.length()} bytes at ${f.absolutePath}" else "clean")
        }
        out += check("settings-file") {
            val f = store.settingsFile
            Check("settings-file", true, "${f.absolutePath} exists=${f.isFile} size=${if (f.isFile) f.length() else 0}")
        }
        out += check("test-urls") {
            val urls = store.data.appSettings.testUrls.lines().filter { it.isNotBlank() }
            Check("test-urls", urls.isNotEmpty(), "${urls.size} configured")
        }
        return out
    }


    private inline fun check(name: String, body: () -> Check): Check = try {
        body()
    } catch (e: Throwable) {
        Check(name, false, "exception ${e.javaClass.simpleName}: ${e.message}")
    }

    fun render(checks: List<Check>): String = buildString {
        appendLine("Shahrah self-test " + java.time.Instant.now())
        appendLine("------------------------------")
        for (c in checks) {
            appendLine((if (c.pass) "PASS " else "FAIL ") + c.name + "  " + c.detail)
        }
        val failed = checks.count { !it.pass }
        appendLine("------------------------------")
        appendLine("result " + checks.size + " checks, " + failed + " failed")
    }

    /** Diagnostics ZIP: logs, self-test, netsh dumps, settings with secrets removed. */
    fun diagnosticsZip(outFile: File, logStore: LogStore): File {
        val checks = run()
        val dir = outFile.parentFile
        dir.mkdirs()
        ZipOutputStream(outFile.outputStream().buffered()).use { zip ->
            fun put(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            put("selftest.txt", render(checks))
            put("logs.txt", logStore.recent().joinToString("\n"))
            for (f in logStore.logFiles()) {
                put("logs/" + f.name, f.readText(Charsets.UTF_8))
            }
            put("routes.txt", dump(net.routes().joinToString("\n") { "${it.prefix} if=${it.ifIndex} metric=${it.metric}" }))
            put("interfaces.txt", dump(net.interfaces().joinToString("\n") { "${it.index} ${it.name} up=${it.up}" }))
            put("ipconfig.txt", ProcessRunner().run(ProcessRunner.systemExe("ipconfig.exe"), listOf("/all")).out)
            put("settings-redacted.json", redactedSettings())
        }
        return outFile
    }

    private fun dump(text: String): String = if (text.isBlank()) "(empty)" else text

    private fun redactedSettings(): String {
        val d = store.data
        val copy = d.copy(
            proxies = d.proxies.map { it.copy(password = null) }
        )
        return kotlinx.serialization.json.Json { prettyPrint = true }
            .encodeToString(hamsafar.desktop.DesktopStoreFile.serializer(), copy)
    }
}
