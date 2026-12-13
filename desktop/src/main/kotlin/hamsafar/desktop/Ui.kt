package hamsafar.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import hamsafar.desktop.win.TunnelMode
import hamsafar.desktop.win.TunnelRuntime
import kotlinx.coroutines.delay
import java.awt.FileDialog
import java.awt.Frame
import java.io.File

/** Shahrah palette tokens (docs/DESIGN.md): teal primary on warm neutrals. */
private val BrandTeal = Color(0xFF0F766E)
private val BrandTealDark = Color(0xFF5EEAD4)
private val LightBg = Color(0xFFFAFAF9)
private val DarkBg = Color(0xFF141413)

private val LightScheme = lightColorScheme(
    primary = BrandTeal,
    onPrimary = Color.White,
    background = LightBg,
    surface = Color.White,
    onSurface = Color(0xFF1C1917)
)
private val DarkScheme = darkColorScheme(
    primary = BrandTealDark,
    onPrimary = Color(0xFF062B27),
    background = DarkBg,
    surface = Color(0xFF1F1E1D),
    onSurface = Color(0xFFEDEBE8)
)

enum class Tab { CONNECT, PROXIES, ROUTES, LOGS, SETTINGS, SELFTEST, ABOUT }

/** All UI state in one holder; one instance per window. */
class UiState(val store: DesktopStore, val logStore: LogStore, val runtime: TunnelRuntime) {
    var tab by mutableStateOf(Tab.CONNECT)
    var busy by mutableStateOf(false)
    var statusText by mutableStateOf("Disconnected")
    var error by mutableStateOf<String?>(null)
    val lines = mutableStateListOf<String>()
    var lang by mutableStateOf(store.data.desktop.language)

    fun refreshStatus() {
        val s = runtime.state()
        statusText = if (!s.active) {
            if (lang == "fa") "قطع" else "Disconnected"
        } else {
            val mode = s.mode.name.lowercase()
            val sub = if (s.tunnelSubnet.isBlank()) "" else " ${s.tunnelSubnet}"
            val flows = " ${s.flows} ${if (lang == "fa") "جریان" else "flows"}"
            "$mode$sub$flows"
        }
    }

    fun appendLog(line: String) {
        lines.add(line)
        while (lines.size > 1500) lines.removeAt(0)
    }
}

fun t(lang: String, en: String, fa: String): String = if (lang == "fa") fa else en

@Composable
fun AppUi(state: UiState) {
    val dark = state.store.data.appSettings.appearance.name == "DARK"
    MaterialTheme(colorScheme = if (dark) DarkScheme else LightScheme) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Row(Modifier.fillMaxSize()) {
                Sidebar(state)
                VerticalDivider(Modifier.fillMaxHeight().width(1.dp))
                Box(Modifier.fillMaxSize().padding(20.dp)) {
                    when (state.tab) {
                        Tab.CONNECT -> ConnectScreen(state)
                        Tab.PROXIES -> ProxiesScreen(state)
                        Tab.ROUTES -> RoutesScreen(state)
                        Tab.LOGS -> LogsScreen(state)
                        Tab.SETTINGS -> SettingsScreen(state)
                        Tab.SELFTEST -> SelfTestScreen(state)
                        Tab.ABOUT -> AboutScreen(state)
                    }
                }
            }
        }
    }
    LaunchedEffect(Unit) {
        state.logStore.addListener { line -> state.appendLog(line) }
        state.logStore.recent().forEach { state.appendLog(it) }
    }
    LaunchedEffect(Unit) {
        while (true) {
            state.refreshStatus()
            delay(1000)
        }
    }
}

@Composable
private fun Sidebar(state: UiState) {
    val lang = state.lang
    Column(
        Modifier.width(190.dp).fillMaxHeight().background(MaterialTheme.colorScheme.surface).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            "Shahrah", fontWeight = FontWeight.Bold, fontSize = 20.sp,
            color = MaterialTheme.colorScheme.primary
        )
        Text(t(lang, "Windows preview 0.1.0", "پیش‌نمایش ویندوز ۰.۱.۰"), fontSize = 11.sp, color = Color.Gray)
        Spacer(Modifier.height(12.dp))
        navItem(state, Tab.CONNECT, t(lang, "Connect", "اتصال"))
        navItem(state, Tab.PROXIES, t(lang, "Proxies", "پروکسی‌ها"))
        navItem(state, Tab.ROUTES, t(lang, "Routes", "مسیرها"))
        navItem(state, Tab.LOGS, t(lang, "Logs", "گزارش‌ها"))
        navItem(state, Tab.SETTINGS, t(lang, "Settings", "تنظیمات"))
        navItem(state, Tab.SELFTEST, t(lang, "Self-test", "خودآزمایی"))
        navItem(state, Tab.ABOUT, t(lang, "About", "درباره"))
        Spacer(Modifier.weight(1f))
        OutlinedButton(onClick = {
            state.busy = true
            Thread {
                val msg = state.runtime.repair()
                state.logStore.log(msg)
                state.error = null
                state.busy = false
            }.start()
        }, modifier = Modifier.fillMaxWidth()) {
            Text(t(lang, "Repair network", "ترمیم شبکه"), fontSize = 12.sp)
        }
    }
}

@Composable
private fun navItem(state: UiState, tab: Tab, label: String) {
    val active = state.tab == tab
    Box(
        Modifier.fillMaxWidth().clickable { state.tab = tab }.padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Text(
            label,
            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}

@Composable
private fun ConnectScreen(state: UiState) {
    val lang = state.lang
    val desktop = state.store.data.desktop
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(t(lang, "Connect", "اتصال"), fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(t(lang, "Capture mode", "حالت ضبط"), modifier = Modifier.width(180.dp))
                    ModePicker(state)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(t(lang, "Status", "وضعیت"), modifier = Modifier.width(180.dp))
                    Text(state.statusText, fontWeight = FontWeight.SemiBold)
                }
                if (state.error != null) {
                    Text(state.error!!, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { connect(state) },
                        enabled = !state.busy && !state.runtime.isConnected()
                    ) { Text(t(lang, "Connect", "اتصال")) }
                    OutlinedButton(
                        onClick = { disconnect(state) },
                        enabled = !state.busy && state.runtime.isConnected()
                    ) { Text(t(lang, "Disconnect", "قطع")) }
                }
                if (desktop.captureMode == CaptureMode.TUN) {
                    Text(
                        t(
                            lang,
                            "TUN mode creates a Wintun adapter and needs administrator rights; the app relaunches elevated.",
                            "حالت TUN آداپتور Wintun می‌سازد و نیاز به دسترسی مدیر دارد؛ برنامه با دسترسی بالا دوباره اجرا می‌شود."
                        ),
                        fontSize = 11.sp, color = Color.Gray
                    )
                }
            }
        }
        Text(t(lang, "Recent activity", "فعالیت اخیر"), fontWeight = FontWeight.SemiBold)
        LazyColumn(Modifier.fillMaxWidth().height(260.dp)) {
            items(state.lines.takeLast(40)) { line ->
                Text(line, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun ModePicker(state: UiState) {
    var open by remember { mutableStateOf(false) }
    val current = state.store.data.desktop.captureMode
    Box {
        OutlinedButton(onClick = { open = true }) {
            Text(if (current == CaptureMode.TUN) "TUN (Wintun)" else "System proxy")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("TUN (Wintun)") }, onClick = {
                open = false
                state.store.update { it.copy(desktop = it.desktop.copy(captureMode = CaptureMode.TUN)) }
            })
            DropdownMenuItem(text = { Text("System proxy") }, onClick = {
                open = false
                state.store.update { it.copy(desktop = it.desktop.copy(captureMode = CaptureMode.SYSTEM_PROXY)) }
            })
        }
    }
}

private fun connect(state: UiState) {
    state.busy = true
    state.error = null
    val mode = state.store.data.desktop.captureMode
    Thread {
        val ok = try {
            when (mode) {
                CaptureMode.TUN -> {
                    if (!hamsafar.desktop.win.Elevation.isAdmin()) {
                        val relaunched = hamsafar.desktop.win.Elevation.relaunchElevated(listOf("--autoconnect"))
                        if (relaunched) {
                            state.logStore.log("elevation-relaunch ok; quitting this instance")
                                                        exitAfterRelaunch()
                        }
                        false
                    } else {
                        state.runtime.connectTun()
                    }
                }
                CaptureMode.SYSTEM_PROXY -> state.runtime.connectSystemProxy()
            }
        } catch (e: Exception) {
            state.logStore.log("connect-fail ${e.javaClass.simpleName}: ${e.message}")
            false
        }
        if (!ok) {
            state.error = t(
                state.lang,
                "Could not connect. Open Logs for the exact failure line.",
                "اتصال برقرار نشد. برای خطای دقیق گزارش‌ها را ببینید."
            )
        }
        state.busy = false
        state.refreshStatus()
    }.start()
}

private fun exitAfterRelaunch() {
    // The elevated instance owns the tunnel now; this one must not keep a
    // second listener or a stale window.
    kotlin.system.exitProcess(0)
}

private fun disconnect(state: UiState) {
    state.busy = true
    Thread {
        runCatching { state.runtime.disconnect() }
        state.busy = false
        state.refreshStatus()
    }.start()
}

@Composable
private fun ProxiesScreen(state: UiState) {
    val lang = state.lang
    var name by remember { mutableStateOf("") }
    var host by remember { mutableStateOf("127.0.0.1") }
    var port by remember { mutableStateOf("10808") }
    var type by remember { mutableStateOf("socks5") }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(t(lang, "Proxies", "پروکسی‌ها"), fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text(
            t(
                lang,
                "Only SOCKS5 and HTTP proxies on a local port (v2rayN, Hiddify, Clash in proxy-only mode).",
                "فقط پروکسی SOCKS5 و HTTP روی پورت محلی (v2rayN، Hiddify، Clash در حالت فقط-پروکسی)."
            ),
            fontSize = 12.sp, color = Color.Gray
        )
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(name, { name = it }, label = { Text(t(lang, "Name", "نام")) }, modifier = Modifier.width(200.dp))
                    OutlinedTextField(host, { host = it }, label = { Text(t(lang, "Host", "میزبان")) }, modifier = Modifier.width(180.dp))
                    OutlinedTextField(port, { port = it }, label = { Text(t(lang, "Port", "پورت")) }, modifier = Modifier.width(110.dp))
                    OutlinedButton(onClick = { type = if (type == "socks5") "http" else "socks5" }) { Text(type.uppercase()) }
                }
                Button(onClick = {
                    val id = "p" + (state.store.data.proxies.maxOfOrNull { it.id.filter(Char::isDigit).toIntOrNull() ?: 0 }?.plus(1) ?: 1)
                    val p = hamsafar.domain.ProxyProfile(
                        id = id,
                        name = name.ifBlank { "proxy-$id" },
                        type = if (type == "socks5") hamsafar.domain.ProxyType.SOCKS5 else hamsafar.domain.ProxyType.HTTP,
                        host = host.trim(),
                        port = port.toIntOrNull() ?: 1080
                    )
                    state.store.update { it.copy(proxies = it.proxies + p) }
                    state.runtime.applySnapshot()
                    name = ""
                }) { Text(t(lang, "Add proxy", "افزودن پروکسی")) }
            }
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(state.store.data.proxies) { p ->
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("${p.name}  ${p.type} ${p.host}:${p.port}", modifier = Modifier.weight(1f))
                        Switch(checked = p.enabled, onCheckedChange = { on ->
                            state.store.update { st ->
                                st.copy(proxies = st.proxies.map { if (it.id == p.id) it.copy(enabled = on) else it })
                            }
                            state.runtime.applySnapshot()
                        })
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(onClick = {
                            state.store.update { st -> st.copy(proxies = st.proxies.filterNot { it.id == p.id }) }
                            state.runtime.applySnapshot()
                        }) { Text(t(lang, "Remove", "حذف")) }
                    }
                }
            }
        }
    }
}

@Composable
private fun RoutesScreen(state: UiState) {
    val lang = state.lang
    var proxyId by remember { mutableStateOf("") }
    var domain by remember { mutableStateOf("") }
    var exe by remember { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(t(lang, "Routes", "مسیرها"), fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text(
            t(
                lang,
                "A route sends its includes to one proxy. Process rules use exe:chrome.exe form.",
                "هر مسیر شامل‌هایش را به یک پروکسی می‌فرستد. قواعد پروسه به شکل exe:chrome.exe است."
            ),
            fontSize = 12.sp, color = Color.Gray
        )
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(proxyId, { proxyId = it }, label = { Text(t(lang, "Proxy id", "شناسه پروکسی")) }, modifier = Modifier.width(140.dp))
                    OutlinedTextField(domain, { domain = it }, label = { Text(t(lang, "Domain", "دامنه")) }, modifier = Modifier.width(220.dp))
                    OutlinedTextField(exe, { exe = it }, label = { Text("exe:chrome.exe") }, modifier = Modifier.width(200.dp))
                }
                Button(onClick = {
                    val rid = "r" + System.currentTimeMillis().toString().takeLast(5)
                    val entry = hamsafar.domain.RouteEntry(
                        id = "e" + System.currentTimeMillis().toString().takeLast(5),
                        domains = if (domain.isBlank()) emptyList() else listOf(domain.trim()),
                        apps = if (exe.isBlank()) emptyList() else listOf(
                            if (exe.startsWith("exe:")) exe.trim() else "exe:" + exe.trim()
                        )
                    )
                    val route = hamsafar.domain.TunnelRoute(
                        id = rid,
                        kind = hamsafar.domain.RouteKind.PROXY,
                        name = domain.ifBlank { exe }.ifBlank { "route" },
                        target = proxyId.trim(),
                        includes = listOf(entry)
                    )
                    state.store.update { it.copy(routes = it.routes + route) }
                    state.runtime.applySnapshot()
                    domain = ""
                    exe = ""
                }) { Text(t(lang, "Add route", "افزودن مسیر")) }
            }
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(state.store.data.routes) { r ->
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("${r.name} -> ${r.target}", fontWeight = FontWeight.SemiBold)
                            val inc = r.includes.joinToString("; ") { e ->
                                (e.domains + e.apps + e.targets + e.ports.map { "port:" + it }).joinToString(",")
                            }
                            Text(inc.ifBlank { "(empty)" }, fontSize = 11.sp, color = Color.Gray)
                        }
                        OutlinedButton(onClick = {
                            state.store.update { st -> st.copy(routes = st.routes.filterNot { it.id == r.id }) }
                            state.runtime.applySnapshot()
                        }) { Text(t(lang, "Remove", "حذف")) }
                    }
                }
            }
        }
    }
}

@Composable
private fun LogsScreen(state: UiState) {
    val lang = state.lang
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(t(lang, "Logs", "گزارش‌ها"), fontSize = 24.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            OutlinedButton(onClick = {
                Thread {
                    val f = File(
                        javax.swing.JFileChooser().apply { selectedFile = File("shahrah-diagnostics.zip") }.let {
                            it.showSaveDialog(null)
                            it.selectedFile
                        }.absolutePath
                    )
                    runCatching { SelfTest(state.store).diagnosticsZip(f, state.logStore) }
                        .onSuccess { state.logStore.log("diagnostics saved to ${f.absolutePath}") }
                        .onFailure { state.logStore.log("diagnostics failed: ${it.message}") }
                }.start()
            }) { Text(t(lang, "Export diagnostics ZIP", "خروجی ZIP تشخیصی")) }
        }
        LazyColumn(Modifier.fillMaxWidth().fillMaxHeight().background(Color(0x11000000)).padding(8.dp)) {
            items(state.lines) { line ->
                Text(line, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun SettingsScreen(state: UiState) {
    val lang = state.lang
    val desktop = state.store.data.desktop
    fun setDesktop(next: DesktopSettings) {
        state.store.update { it.copy(desktop = next) }
        state.lang = next.language
    }
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(t(lang, "Settings", "تنظیمات"), fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(t(lang, "IPv6 policy (TUN)", "سیاست IPv6 در TUN"), modifier = Modifier.width(220.dp))
            OutlinedButton(onClick = {
                setDesktop(desktop.copy(ipv6Policy = if (desktop.ipv6Policy == Ipv6Policy.DROP) Ipv6Policy.ROUTE else Ipv6Policy.DROP))
            }) { Text(desktop.ipv6Policy.name) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(t(lang, "Fake DNS TTL (s)", "TTL دی‌ان‌اس جعلی (ثانیه)"), modifier = Modifier.width(220.dp))
            var ttl by remember { mutableStateOf(desktop.fakeDnsTtlSec.toString()) }
            OutlinedTextField(ttl, { ttl = it }, modifier = Modifier.width(100.dp))
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = {
                ttl.toIntOrNull()?.let { setDesktop(desktop.copy(fakeDnsTtlSec = it.coerceIn(10, 3600))) }
            }) { Text(t(lang, "Save", "ذخیره")) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(t(lang, "Tunnel subnet override", "زیرشبکه دلخواه تونل"), modifier = Modifier.width(220.dp))
            var sub by remember { mutableStateOf(desktop.tunnelSubnetOverride) }
            OutlinedTextField(sub, { sub = it }, modifier = Modifier.width(180.dp))
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = { setDesktop(desktop.copy(tunnelSubnetOverride = sub.trim())) }) {
                Text(t(lang, "Save", "ذخیره"))
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(t(lang, "Kill switch", "سوییچ قطع"), modifier = Modifier.width(220.dp))
            Switch(checked = desktop.killSwitch, onCheckedChange = { setDesktop(desktop.copy(killSwitch = it)) })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(t(lang, "Force DNS on all adapters", "اجبار DNS روی همه آداپتورها"), modifier = Modifier.width(220.dp))
            Switch(checked = desktop.forceDnsEverywhere, onCheckedChange = { setDesktop(desktop.copy(forceDnsEverywhere = it)) })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(t(lang, "Block QUIC", "مسدودسازی QUIC"), modifier = Modifier.width(220.dp))
            val s = state.store.data.appSettings
            Switch(checked = s.blockQuic, onCheckedChange = { on ->
                state.store.update { it.copy(appSettings = it.appSettings.copy(blockQuic = on)) }
                state.runtime.applySnapshot()
            })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(t(lang, "System proxy port", "پورت پروکسی سیستمی"), modifier = Modifier.width(220.dp))
            var p by remember { mutableStateOf(desktop.systemProxyPort.toString()) }
            OutlinedTextField(p, { p = it }, modifier = Modifier.width(100.dp))
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = {
                p.toIntOrNull()?.let { setDesktop(desktop.copy(systemProxyPort = it.coerceIn(1024, 65535))) }
            }) { Text(t(lang, "Save", "ذخیره")) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(t(lang, "Language", "زبان"), modifier = Modifier.width(220.dp))
            OutlinedButton(onClick = { setDesktop(desktop.copy(language = if (lang == "fa") "en" else "fa")) }) {
                Text(if (lang == "fa") "English" else "فارسی")
            }
        }

        Spacer(Modifier.height(8.dp))
        Text(t(lang, "Backup", "پشتیبان‌گیری"), fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        var passphrase by remember { mutableStateOf("") }
        var includeSecrets by remember { mutableStateOf(true) }
        var backupStatus by remember { mutableStateOf<String?>(null) }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(t(lang, "Passphrase (optional)", "رمز عبور (اختیاری)"), modifier = Modifier.width(220.dp))
            OutlinedTextField(
                value = passphrase,
                onValueChange = { passphrase = it },
                singleLine = true,
                modifier = Modifier.width(260.dp)
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(t(lang, "Include secrets", "شامل کردن رمزها"), modifier = Modifier.width(220.dp))
            Switch(checked = includeSecrets, onCheckedChange = { includeSecrets = it })
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = {
                val dlg = FileDialog(null as Frame?, t(lang, "Export backup", "خروجی بکاپ"), FileDialog.SAVE)
                dlg.file = "shahrah-backup.json"
                dlg.isVisible = true
                val dir = dlg.directory
                val file = dlg.file
                if (dir != null && file != null) {
                    val target = File(dir, file)
                    runCatching {
                        val payload = state.store.exportBackup(
                            passphrase = passphrase.ifBlank { null },
                            includeSecrets = includeSecrets
                        )
                        target.writeText(payload, Charsets.UTF_8)
                    }.onSuccess {
                        backupStatus = t(lang, "Saved: ${target.absolutePath}", "ذخیره شد: ${target.absolutePath}")
                    }.onFailure { e ->
                        backupStatus = t(lang, "Export failed: ${e.message}", "خطا در خروجی: ${e.message}")
                    }
                }
            }) { Text(t(lang, "Export backup", "خروجی بکاپ")) }

            OutlinedButton(onClick = {
                val dlg = FileDialog(null as Frame?, t(lang, "Import backup", "ورودی بکاپ"), FileDialog.LOAD)
                dlg.isVisible = true
                val dir = dlg.directory
                val file = dlg.file
                if (dir != null && file != null) {
                    val target = File(dir, file)
                    runCatching {
                        val text = target.readText(Charsets.UTF_8)
                        val outcome = state.store.importBackup(text, passphrase = passphrase.ifBlank { null })
                        state.runtime.applySnapshot()
                        outcome
                    }.onSuccess { outcome ->
                        val notes = if (outcome.warnings.isEmpty()) "" else " — " + outcome.warnings.joinToString("; ")
                        backupStatus = t(lang, "Imported${notes}", "بازیابی انجام شد${notes}")
                    }.onFailure { e ->
                        backupStatus = t(lang, "Import failed: ${e.message}", "خطا در بازیابی: ${e.message}")
                    }
                }
            }) { Text(t(lang, "Import backup", "ورودی بکاپ")) }
        }
        backupStatus?.let { msg ->
            Text(msg, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun SelfTestScreen(state: UiState) {
    val lang = state.lang
    var output by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(t(lang, "Self-test", "خودآزمایی"), fontSize = 24.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Button(onClick = {
                running = true
                Thread {
                    val test = SelfTest(state.store)
                    output = test.render(test.run())
                    running = false
                }.start()
            }, enabled = !running) { Text(t(lang, "Run", "اجرا")) }
        }
        Text(
            t(
                lang,
                "Same checks as Shahrah.exe --selftest. Nothing here modifies routes.",
                "همان بررسی‌های Shahrah.exe --selftest. این بخش مسیری را تغییر نمی‌دهد."
            ),
            fontSize = 12.sp, color = Color.Gray
        )
        Text(output.ifBlank { t(lang, "(not run yet)", "(هنوز اجرا نشده)") }, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
    }
}

@Composable
private fun AboutScreen(state: UiState) {
    val lang = state.lang
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(t(lang, "About", "درباره"), fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text("Shahrah for Windows 0.1.0 (preview)", fontWeight = FontWeight.SemiBold)
        Text(
            t(
                lang,
                "Same route engine as the Android app. Proxies: SOCKS5 and HTTP only. Bundles the unmodified Wintun DLL (WireGuard LLC); see NOTICE.",
                "همان موتور مسیریابی اپ اندروید. پروکسی‌ها: فقط SOCKS5 و HTTP. شامل DLL بدون تغییر Wintun (WireGuard LLC)؛ NOTICE را ببینید."
            ),
            fontSize = 12.sp
        )
        Text(
            t(
                lang,
                "This build is unsigned: SmartScreen you see on first launch is expected. Verify the SHA-256 in SHA256SUMS before running.",
                "این نسخه امضا نشده است: هشدار SmartScreen در اولین اجرا طبیعی است. پیش از اجرا SHA-256 را با فایل SHA256SUMS بسنجید."
            ),
            fontSize = 12.sp, color = Color.Gray
        )
        Text("https://github.com/aparouz3/hamsafar", fontSize = 12.sp)
    }
}
