package hamsafar.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.ClipData
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import hamsafar.app.HamsafarApp
import hamsafar.app.R
import hamsafar.app.vpn.HamsafarVpnService
import hamsafar.app.vpn.TunnelLog
import hamsafar.app.vpn.VpnStatus
import hamsafar.domain.AppSettings
import hamsafar.domain.DefaultRoute
import hamsafar.domain.DnsMode
import hamsafar.domain.ProxyProfile
import hamsafar.domain.ProxyType
import hamsafar.domain.localsocks.LanAllowList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

// ---------------------------------------------------------------- navigation

private sealed interface Screen {
    data object Home : Screen
    data object Routes : Screen
    data class RouteDetail(val routeId: String) : Screen
    data object Proxies : Screen
    data class ProxyEdit(val profile: ProxyProfile?) : Screen
    data object Global : Screen
    data object Overview : Screen
    data object Settings : Screen
    data object Permissions : Screen
}

/** Parent screen for the hardware back button; null means "exit". */
private fun parentOf(screen: Screen): Screen? = when (screen) {
    Screen.Home -> null
    Screen.Routes, Screen.Proxies, Screen.Global, Screen.Settings -> Screen.Home
    Screen.Overview, Screen.Permissions -> Screen.Settings
    is Screen.RouteDetail -> Screen.Routes
    is Screen.ProxyEdit -> if (screen.profile == null) Screen.Proxies else Screen.RouteDetail(screen.profile.id)
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
fun HamsafarRoot(onToggleVpn: () -> Unit) {
    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
    val context = LocalContext.current
    val reconnect: () -> Unit = { restartTunnelIfRunning(context) }

    // v0.7.15 watchdog hooks: name + first-frame time per screen, so a
    // freeze carries the screen and its open time in the log.
    fun screenName(s: Screen): String = when (s) {
        Screen.Home -> "home"
        Screen.Routes -> "routes"
        Screen.Proxies -> "proxies"
        Screen.Global -> "globals"
        Screen.Settings -> "settings"
        Screen.Overview -> "overview"
        Screen.Permissions -> "permissions"
        is Screen.ProxyEdit -> "proxy-edit"
        is Screen.RouteDetail -> "route"
    }
    var navAtMs by remember { mutableStateOf(SystemClock.uptimeMillis()) }
    val nav: (Screen) -> Unit = { next ->
        navAtMs = SystemClock.uptimeMillis()
        screen = next
    }
    LaunchedEffect(screen) {
        val name = screenName(screen)
        UiWatchdog.setScreen(name)
        withFrameNanos {
            UiWatchdog.screenOpened(name, navAtMs)
        }
    }

    // Back button: one press steps back one screen. On Home, two presses
    // within 2 s exit the app; the first press only warns.
    val exitHint = stringResource(R.string.exit_confirm)
    var lastBackPressMs by remember { mutableStateOf(0L) }
    BackHandler {
        val parent = parentOf(screen)
        if (parent != null) {
            nav(parent)
        } else {
            val now = SystemClock.uptimeMillis()
            if (now - lastBackPressMs < 2000L) {
                context.findActivity()?.finish()
            } else {
                lastBackPressMs = now
                Toast.makeText(context, exitHint, Toast.LENGTH_SHORT).show()
            }
        }
    }

    when (val s = screen) {
        Screen.Home -> HomeScreen(
            onRoutes = { nav(Screen.Routes) },
            onProxies = { nav(Screen.Proxies) },
            onGlobal = { nav(Screen.Global) },
            onSettings = { nav(Screen.Settings) },
            onToggleVpn = onToggleVpn
        )

        Screen.Routes -> RoutesScreen(
            onBack = { nav(Screen.Home) },
            onEditRoute = { nav(Screen.RouteDetail(it)) },
            onOpenProxies = { nav(Screen.Proxies) },
            onOpenOverview = { nav(Screen.Overview) }
        )

        is Screen.RouteDetail -> RouteDetailScreen(
            routeId = s.routeId,
            onBack = { nav(Screen.Routes) },
            onEditProxy = { nav(Screen.ProxyEdit(it)) }
        )

        Screen.Proxies -> ProxiesScreen(
            onBack = { nav(Screen.Home) },
            onEditProxy = { nav(Screen.ProxyEdit(it)) },
            onOpenRoutes = { nav(Screen.Routes) }
        )

        is Screen.ProxyEdit -> ProxyEditScreen(
            initial = s.profile,
            onBack = { nav(Screen.Proxies) }
        )

        Screen.Global -> GlobalExclusionsScreen(
            onBack = { nav(Screen.Home) },
            onReconnect = reconnect
        )

        Screen.Overview -> OverviewScreen(onBack = { nav(Screen.Settings) })

        Screen.Settings -> SettingsScreen(
            onBack = { nav(Screen.Home) },
            onOverview = { nav(Screen.Overview) },
            onPermissions = { nav(Screen.Permissions) }
        )
        Screen.Permissions -> PermissionsScreen(onBack = { nav(Screen.Settings) })
    }
}

/**
 * App exclusions are applied when the tunnel is built, so a running tunnel
 * must be rebuilt. Stop then start; the short delay lets the service tear
 * down the old descriptor before the new consent-free start.
 */
private fun restartTunnelIfRunning(context: Context) {
    val status = VpnStatus.snapshot.value
    if (status.state != VpnStatus.State.RUNNING && status.state != VpnStatus.State.STARTING) return
    context.startService(HamsafarVpnService.stopIntent(context))
    Handler(Looper.getMainLooper()).postDelayed({
        runCatching { context.startService(HamsafarVpnService.startIntent(context)) }
    }, 900)
}

// -------------------------------------------------------------------- home

@Composable
private fun HomeScreen(
    onRoutes: () -> Unit,
    onProxies: () -> Unit,
    onGlobal: () -> Unit,
    onSettings: () -> Unit,
    onToggleVpn: () -> Unit
) {
    val status by VpnStatus.snapshot.collectAsState()
    val stateText = when (status.state) {
        VpnStatus.State.IDLE -> stringResource(R.string.vpn_state_idle)
        VpnStatus.State.STARTING -> stringResource(R.string.vpn_state_starting)
        VpnStatus.State.RUNNING -> stringResource(R.string.vpn_state_running)
        VpnStatus.State.STOPPING -> stringResource(R.string.vpn_state_stopping)
        VpnStatus.State.ERROR -> stringResource(R.string.vpn_state_error, status.message ?: "")
    }
    val isRunning = status.state == VpnStatus.State.RUNNING || status.state == VpnStatus.State.STARTING

    Scaffold(
        topBar = { HamsafarTopBar(stringResource(R.string.app_name)) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.height(48.dp))
            Text(stateText, style = MaterialTheme.typography.headlineMedium)
            if (status.state == VpnStatus.State.RUNNING) {
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.vpn_active_flows, status.activeFlows),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            Spacer(Modifier.height(32.dp))
            Button(
                onClick = onToggleVpn,
                enabled = status.state != VpnStatus.State.STOPPING,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
            ) {
                Text(
                    stringResource(
                        if (isRunning) R.string.vpn_disconnect else R.string.vpn_connect
                    )
                )
            }
            Spacer(Modifier.height(16.dp))
            OutlinedButton(onClick = onRoutes, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.routes_title))
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = onProxies, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.proxies_title))
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = onGlobal, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.global_title))
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = onSettings, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.nav_settings))
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HamsafarTopBar(title: String, onBack: (() -> Unit)? = null) {
    TopAppBar(
        title = { Text(title) },
        navigationIcon = {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.action_back)
                    )
                }
            }
        }
    )
}

// ------------------------------------------------------------ proxy editing

@Composable
private fun ProxyEditScreen(initial: ProxyProfile?, onBack: () -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as HamsafarApp).container
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var type by remember { mutableStateOf(initial?.type ?: ProxyType.SOCKS5) }
    var host by remember { mutableStateOf(initial?.host ?: "") }
    var port by remember { mutableStateOf(initial?.port?.toString() ?: "1080") }
    var username by remember { mutableStateOf(initial?.username ?: "") }
    var password by remember { mutableStateOf(initial?.password ?: "") }
    var providerApp by remember { mutableStateOf(initial?.providerApp) }
    var showPicker by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // v0.7.15 freeze fix: single getApplicationInfo lookup, never the
    // full installed-apps walk; still off composition.
    var appName by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(context, providerApp) {
        appName = providerApp?.let { pkg ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString() }
                    .getOrNull()
            }
        }
    }
    val loopWarning = providerApp == null && (host.trim() == "127.0.0.1" || host.trim().equals("localhost", true))
    val errNameRequired = stringResource(R.string.error_name_required)
    val errHostRequired = stringResource(R.string.error_host_required)
    val errPortInvalid = stringResource(R.string.error_port_invalid)

    Scaffold(topBar = { HamsafarTopBar(stringResource(R.string.proxy_edit_title), onBack) }) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            Field(stringResource(R.string.proxy_name), name) { name = it }
            Spacer(Modifier.height(12.dp))
            Box {
                OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.proxy_type) + ": " + type.name)
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    ProxyType.entries.forEach { t ->
                        DropdownMenuItem(
                            text = { Text(t.name) },
                            onClick = { type = t; expanded = false }
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Field(stringResource(R.string.proxy_host), host) { host = it }
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = port,
                onValueChange = { port = it.filter { c -> c.isDigit() } },
                label = { Text(stringResource(R.string.proxy_port)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(12.dp))
            Field(stringResource(R.string.proxy_username_optional), username) { username = it }
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text(stringResource(R.string.proxy_password_optional)) },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = { showPicker = true }, modifier = Modifier.fillMaxWidth()) {
                Text(
                    if (providerApp == null) stringResource(R.string.proxy_provider_app)
                    else stringResource(R.string.proxy_provider_app) + ": " + (appName ?: providerApp)
                )
            }
            if (providerApp != null) {
                TextButton(onClick = { providerApp = null }) {
                    Text(stringResource(R.string.proxy_provider_app_clear))
                }
            }
            if (loopWarning) {
                Text(
                    stringResource(R.string.proxy_provider_app_loop_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            error?.let {
                Spacer(Modifier.height(12.dp))
                Text(it, color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = {
                    val portNum = port.toIntOrNull()
                    when {
                        name.isBlank() -> error = errNameRequired
                        host.isBlank() -> error = errHostRequired
                        portNum == null || portNum !in 1..65535 -> error = errPortInvalid
                        else -> {
                            val profile = ProxyProfile(
                                id = initial?.id ?: UUID.randomUUID().toString(),
                                name = name.trim(),
                                type = type,
                                host = host.trim(),
                                port = portNum,
                                username = username.takeIf { it.isNotBlank() },
                                password = password.takeIf { it.isNotEmpty() },
                                providerApp = providerApp,
                                enabled = initial?.enabled ?: true
                            ).sanitized()
                            scope.launch {
                                container.proxies.upsert(profile)
                                onBack()
                            }
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(R.string.action_save)) }
            Spacer(Modifier.height(16.dp))
            if (initial != null) {
                var confirmDelete by remember { mutableStateOf(false) }
                OutlinedButton(
                    onClick = { confirmDelete = true },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(R.string.route_delete_proxy)) }
                if (confirmDelete) {
                    AlertDialog(
                        onDismissRequest = { confirmDelete = false },
                        title = { Text(stringResource(R.string.proxy_delete_title)) },
                        text = { Text(stringResource(R.string.proxy_delete_route_in_use)) },
                        confirmButton = {
                            TextButton(onClick = {
                                scope.launch {
                                    // Routes must never keep pointing at a
                                    // proxy that no longer exists.
                                    container.routes.deleteTargeting(initial.id)
                                    container.proxies.delete(initial.id)
                                    onBack()
                                }
                            }) { Text(stringResource(R.string.action_delete)) }
                        },
                        dismissButton = {
                            TextButton(onClick = { confirmDelete = false }) {
                                Text(stringResource(R.string.action_cancel))
                            }
                        }
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
    if (showPicker) {
        AppPickerDialog(
            initialSelected = if (providerApp == null) emptySet() else setOf(providerApp!!),
            onDismiss = { showPicker = false },
            onConfirm = { picked ->
                providerApp = picked.firstOrNull()
                showPicker = false
            }
        )
    }
}

@Composable
private fun Field(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
}

// ----------------------------------------------------------------- settings

@Composable
private fun SettingsScreen(
    onBack: () -> Unit,
    onOverview: () -> Unit,
    onPermissions: () -> Unit
) {
    val context = LocalContext.current
    val container = (context.applicationContext as HamsafarApp).container
    val settings by container.settings.settings.collectAsState(initial = AppSettings())
    val scope = rememberCoroutineScope()
    var showLog by remember { mutableStateOf(false) }
    var selfTest by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var sinkholeText by remember(settings.suspectSinkholeCidrs) {
        mutableStateOf(settings.suspectSinkholeCidrs)
    }
    var testUrlsText by remember(settings.testUrls) {
        mutableStateOf(settings.testUrls)
    }
    var portText by remember(settings.localProxyPort) {
        mutableStateOf(settings.localProxyPort.toString())
    }
    val portError = stringResource(R.string.settings_local_proxy_invalid)
    val portInvalid = portText.toIntOrNull()?.let { it !in 1024..65535 } ?: true

    var lanPortText by remember(settings.lanPort) { mutableStateOf(settings.lanPort.toString()) }
    var lanUserText by remember(settings.lanUsername) { mutableStateOf(settings.lanUsername) }
    var lanPassText by remember(settings.lanPassword) { mutableStateOf(settings.lanPassword) }
    var lanCidrsText by remember(settings.lanExtraCidrs) { mutableStateOf(settings.lanExtraCidrs) }

    // ---- backup (v3): SAF write/read + passphrase + preview confirmation
    var exportDialog by remember { mutableStateOf(false) }
    var exportIncludeSecrets by remember { mutableStateOf(false) }
    var exportPassphrase by remember { mutableStateOf("") }
    var importContents by remember { mutableStateOf<hamsafar.domain.BackupContents?>(null) }
    var importPreviewText by remember { mutableStateOf<String?>(null) }
    var importPassphrase by remember { mutableStateOf("") }
    var importError by remember { mutableStateOf<String?>(null) }
    var pendingImportText by remember { mutableStateOf<String?>(null) }
    val appVersionName = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "?"
    }

    fun buildExportText(passphrase: String?, includeSecrets: Boolean): String {
        val proxies = kotlinx.coroutines.runBlocking { container.proxies.current() }
        val routes = kotlinx.coroutines.runBlocking { container.routes.current() }
        val globals = kotlinx.coroutines.runBlocking { container.globalExclusions.current() }
        return hamsafar.domain.BackupCodec.exportV3(
            settings = settings,
            proxies = proxies,
            routes = routes,
            globalExclusions = globals,
            appVersion = appVersionName,
            includeSecrets = includeSecrets,
            encryptedPassphrase = passphrase
        )
    }

    fun readBackupText(text: String, passphrase: String?): hamsafar.domain.BackupContents {
        try {
            return hamsafar.domain.BackupCodec.read(text, passphrase)
        } catch (e: hamsafar.domain.ExportException) {
            if (!hamsafar.domain.BackupCodec.isEncrypted(text)) throw e
            // Encrypted with a passphrase we do not have (or a wrong one).
            throw hamsafar.domain.ExportException("passphrase-required", e)
        }
    }

    /** Parses in the background and prints the counts the confirm dialog shows. */
    suspend fun loadForPreview(
        text: String,
        passphrase: String?
    ): Pair<hamsafar.domain.BackupContents, hamsafar.domain.ImportPreview> {
        val contents = readBackupText(text, passphrase)
        val existing = hamsafar.domain.BackupCodec.ExistingData(
            proxyIds = withContext(Dispatchers.IO) { container.proxies.current().map { it.id }.toSet() },
            routeIds = withContext(Dispatchers.IO) { container.routes.current().map { it.id }.toSet() }
        )
        val preview = hamsafar.domain.BackupCodec.preview(contents, existing)
        return contents to preview
    }

    fun formatPreview(p: hamsafar.domain.ImportPreview): String = buildString {
        append("Backup v${p.fromVersion}")
        p.appVersion?.let { append(" from v$it") }
        append("\n\n")
        append("• ${p.proxies} proxies, ${p.routes} routes, ${p.globalExclusions} exclusions\n")
        append(if (p.hasSettings) "• includes settings\n" else "• no settings in this backup\n")
        if (p.proxyIdCollisions.isNotEmpty() || p.routeIdCollisions.isNotEmpty()) {
            append("• ${p.proxyIdCollisions.size + p.routeIdCollisions.size} id collisions (merge renames them)\n")
        }
        p.warnings.forEach { append("⚠ $it\n") }
        append("\nMerge appends without touching what you have; Replace wipes proxies/routes/settings first.")
    }

    fun applyImport(contents: hamsafar.domain.BackupContents, mode: hamsafar.domain.ImportMode) {
        scope.launch(Dispatchers.IO) {
            val existing = hamsafar.domain.BackupCodec.ExistingData(
                proxyIds = container.proxies.current().map { it.id }.toSet(),
                routeIds = container.routes.current().map { it.id }.toSet()
            )
            val plan = hamsafar.domain.BackupCodec.plan(contents, existing, mode)
            if (mode == hamsafar.domain.ImportMode.REPLACE) {
                container.proxies.current().forEach { container.proxies.delete(it.id) }
                plan.proxies.forEach { container.proxies.upsert(it) }
                container.routes.replaceAll(plan.routes)
                container.globalExclusions.replaceAll(plan.globalExclusions)
            } else {
                // MERGE: plan rows carry collision-free ids; append them.
                plan.proxies.forEach { container.proxies.upsert(it) }
                plan.routes.forEach { container.routes.upsert(it) }
                val mergedGlobals = (container.globalExclusions.current() + plan.globalExclusions)
                container.globalExclusions.replaceAll(mergedGlobals)
            }
            // Settings replace only on REPLACE; a merge must not silently
            // rewrite the user's current switches.
            if (mode == hamsafar.domain.ImportMode.REPLACE) {
                plan.settings?.let { s ->
                    container.settings.update { cur ->
                        s.copy(killSwitch = cur.killSwitch && s.killSwitch)
                    }
                }
            }
            withContext(Dispatchers.Main) {
                Toast.makeText(context, "Imported (${plan.progressNote})", Toast.LENGTH_SHORT).show()
                importContents = null
                importPreviewText = null
                if (mode == hamsafar.domain.ImportMode.REPLACE) restartTunnelIfRunning(context)
            }
        }
    }

    val exportWriter = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val pass = exportPassphrase.trim().ifEmpty { null }
        scope.launch(Dispatchers.IO) {
            val ok = runCatching {
                val text = buildExportText(pass, exportIncludeSecrets)
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(text.toByteArray(Charsets.UTF_8))
                } ?: error("cannot open the chosen file")
            }
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    context,
                    if (ok.isSuccess) {
                        if (pass != null) "Backup written (encrypted)" else "Backup written"
                    } else "Export failed: ${ok.exceptionOrNull()?.message}",
                    Toast.LENGTH_LONG
                ).show()
                if (ok.isSuccess) exportDialog = false
            }
        }
    }

    val importPicker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            val text = runCatching {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            }.getOrNull()
            if (text == null) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Cannot read that file", Toast.LENGTH_LONG).show()
                }
                return@launch
            }
            val needsPass = hamsafar.domain.BackupCodec.isEncrypted(text)
            if (needsPass) {
                withContext(Dispatchers.Main) {
                    pendingImportText = text
                    importPassphrase = ""
                    importError = null
                }
                return@launch
            }
            val loaded = runCatching { loadForPreview(text, null) }
            withContext(Dispatchers.Main) {
                loaded.onSuccess { (contents, preview) ->
                    importContents = contents
                    importPreviewText = formatPreview(preview)
                    importError = null
                }.onFailure {
                    importError = it.message
                }
            }
        }
    }

    Scaffold(topBar = { HamsafarTopBar(stringResource(R.string.nav_settings), onBack) }) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            Text(stringResource(R.string.settings_default_route), style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(8.dp))
            Row {
                FilterChipButton(
                    label = "DIRECT",
                    selected = settings.defaultRoute == DefaultRoute.DIRECT,
                    onClick = { scope.launch { container.settings.update { it.copy(defaultRoute = DefaultRoute.DIRECT) } } }
                )
                Spacer(Modifier.width(12.dp))
                FilterChipButton(
                    label = "BLOCK",
                    selected = settings.defaultRoute == DefaultRoute.BLOCK,
                    onClick = { scope.launch { container.settings.update { it.copy(defaultRoute = DefaultRoute.BLOCK) } } }
                )
            }
            Spacer(Modifier.height(20.dp))
            SwitchRow(
                label = stringResource(R.string.settings_kill_switch),
                checked = settings.killSwitch,
                onChange = { v ->
                    scope.launch { container.settings.update { it.copy(killSwitch = v) } }
                }
            )
            SwitchRow(
                label = stringResource(R.string.settings_udp_over_proxy),
                checked = settings.udpOverProxy,
                onChange = { v ->
                    scope.launch { container.settings.update { it.copy(udpOverProxy = v) } }
                }
            )
            SwitchRow(
                label = stringResource(R.string.settings_lan_bypass),
                checked = settings.lanBypass,
                onChange = { v ->
                    scope.launch { container.settings.update { it.copy(lanBypass = v) } }
                }
            )
            SwitchRow(
                label = stringResource(R.string.settings_auto_isolate),
                checked = settings.autoIsolate,
                onChange = { v ->
                    scope.launch { container.settings.update { it.copy(autoIsolate = v) } }
                }
            )
            SwitchRow(
                label = "Block QUIC (UDP 443)",
                checked = settings.blockQuic,
                onChange = { v ->
                    scope.launch { container.settings.update { it.copy(blockQuic = v) } }
                }
            )
            SwitchRow(
                label = "Poisoned DNS: fall back to first proxy",
                checked = settings.poisonedDnsFallback,
                onChange = { v ->
                    scope.launch { container.settings.update { it.copy(poisonedDnsFallback = v) } }
                }
            )
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = sinkholeText,
                    onValueChange = { sinkholeText = it },
                    label = { Text("Suspect sinkhole CIDRs") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(12.dp))
                Button(
                    onClick = {
                        val v = sinkholeText.trim().ifEmpty { "10.10.34.0/24" }
                        scope.launch { container.settings.update { it.copy(suspectSinkholeCidrs = v) } }
                    },
                    enabled = sinkholeText.trim() != settings.suspectSinkholeCidrs
                ) { Text(stringResource(R.string.action_save)) }
            }
            SwitchRow(
                label = stringResource(R.string.settings_auto_ping),
                checked = settings.autoPingOnList,
                onChange = { v ->
                    scope.launch { container.settings.update { it.copy(autoPingOnList = v) } }
                }
            )
            SwitchRow(
                label = stringResource(R.string.settings_sort_latency),
                checked = settings.sortByLatency,
                onChange = { v ->
                    scope.launch { container.settings.update { it.copy(sortByLatency = v) } }
                }
            )
            SwitchRow(
                label = stringResource(R.string.settings_legacy_sni_wait),
                checked = settings.legacySniWait,
                onChange = { v ->
                    scope.launch { container.settings.update { it.copy(legacySniWait = v) } }
                }
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = testUrlsText,
                onValueChange = { testUrlsText = it },
                label = { Text(stringResource(R.string.settings_test_urls)) },
                maxLines = 4,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(4.dp))
            Button(
                onClick = {
                    val v = testUrlsText.trim().ifEmpty { AppSettings.DEFAULT_TEST_URLS }
                    scope.launch { container.settings.update { it.copy(testUrls = v) } }
                },
                enabled = testUrlsText.trim() != settings.testUrls
            ) { Text(stringResource(R.string.action_save)) }
            Spacer(Modifier.height(20.dp))
            Text(stringResource(R.string.settings_dns_mode), style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(8.dp))
            Row {
                FilterChipButton(
                    label = stringResource(R.string.settings_dns_fake_ip),
                    selected = settings.dnsMode == DnsMode.FAKE_IP,
                    onClick = { scope.launch { container.settings.update { it.copy(dnsMode = DnsMode.FAKE_IP) } } }
                )
                Spacer(Modifier.width(12.dp))
                FilterChipButton(
                    label = stringResource(R.string.settings_dns_routed),
                    selected = settings.dnsMode == DnsMode.ROUTED,
                    onClick = { scope.launch { container.settings.update { it.copy(dnsMode = DnsMode.ROUTED) } } }
                )
            }
            Spacer(Modifier.height(20.dp))
            Text(
                stringResource(R.string.settings_local_proxy),
                style = MaterialTheme.typography.titleSmall
            )
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(
                    R.string.settings_local_proxy_hint,
                    settings.effectiveLocalProxyPort()
                ),
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter { c -> c.isDigit() }.take(5) },
                    label = { Text(stringResource(R.string.proxy_port)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    isError = portInvalid,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(12.dp))
                Button(
                    onClick = {
                        val port = portText.toIntOrNull() ?: return@Button
                        scope.launch {
                            container.settings.update { it.copy(localProxyPort = port) }
                            // The listener is bound at tunnel start; apply now.
                            restartTunnelIfRunning(context)
                        }
                    },
                    enabled = !portInvalid && portText.toIntOrNull() != settings.localProxyPort
                ) { Text(stringResource(R.string.action_save)) }
            }
            if (portInvalid) {
                Spacer(Modifier.height(4.dp))
                Text(
                    portError,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall
                )
            }

            Spacer(Modifier.height(20.dp))
            Text(stringResource(R.string.settings_lan_share), style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.settings_lan_share_hint),
                style = MaterialTheme.typography.bodySmall
            )
            SwitchRow(
                label = stringResource(R.string.settings_lan_share_enable),
                checked = settings.lanShare,
                onChange = { v ->
                    scope.launch {
                        val password = if (v && settings.lanPassword.isEmpty()) {
                            LanAllowList.generatePassword()
                        } else settings.lanPassword
                        container.settings.update { it.copy(lanShare = v, lanPassword = password) }
                    }
                }
            )
            if (settings.lanShare) {
                val lanPortInvalid = lanPortText.toIntOrNull()?.let { it !in 1024..65535 } ?: true
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = lanPortText,
                        onValueChange = { lanPortText = it.filter { c -> c.isDigit() }.take(5) },
                        label = { Text(stringResource(R.string.proxy_port)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        isError = lanPortInvalid,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(12.dp))
                    Button(
                        onClick = {
                            val port = lanPortText.toIntOrNull() ?: return@Button
                            scope.launch { container.settings.update { it.copy(lanPort = port) } }
                        },
                        enabled = !lanPortInvalid && lanPortText.toIntOrNull() != settings.lanPort
                    ) { Text(stringResource(R.string.action_save)) }
                }
                if (lanPortInvalid) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        portError,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                SwitchRow(
                    label = stringResource(R.string.settings_lan_auth),
                    checked = settings.lanAuth,
                    onChange = { v ->
                        scope.launch { container.settings.update { it.copy(lanAuth = v) } }
                    }
                )
                if (settings.lanAuth) {
                    OutlinedTextField(
                        value = lanUserText,
                        onValueChange = { lanUserText = it },
                        label = { Text(stringResource(R.string.settings_lan_username)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = lanPassText,
                            onValueChange = { lanPassText = it },
                            label = { Text(stringResource(R.string.settings_lan_password)) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(12.dp))
                        OutlinedButton(
                            onClick = { lanPassText = LanAllowList.generatePassword() }
                        ) { Text(stringResource(R.string.settings_lan_generate)) }
                    }
                    Spacer(Modifier.height(4.dp))
                    Button(
                        onClick = {
                            scope.launch {
                                container.settings.update {
                                    it.copy(
                                        lanUsername = lanUserText.trim().ifEmpty { AppSettings.DEFAULT_LAN_USERNAME },
                                        lanPassword = lanPassText
                                    )
                                }
                            }
                        },
                        enabled = lanUserText != settings.lanUsername || lanPassText != settings.lanPassword
                    ) { Text(stringResource(R.string.action_save)) }
                }
                SwitchRow(
                    label = stringResource(R.string.settings_lan_allow_private),
                    checked = settings.lanAllowPrivate,
                    onChange = { v ->
                        scope.launch { container.settings.update { it.copy(lanAllowPrivate = v) } }
                    }
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = lanCidrsText,
                        onValueChange = { lanCidrsText = it },
                        label = { Text(stringResource(R.string.settings_lan_extra_cidrs)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(12.dp))
                    Button(
                        onClick = {
                            scope.launch { container.settings.update { it.copy(lanExtraCidrs = lanCidrsText.trim()) } }
                        },
                        enabled = lanCidrsText.trim() != settings.lanExtraCidrs
                    ) { Text(stringResource(R.string.action_save)) }
                }
                Spacer(Modifier.height(8.dp))
                val lanStatus = hamsafar.app.vpn.LanShare.statusText()
                if (lanStatus != null) {
                    Text(lanStatus, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(4.dp))
                }
            }

            Spacer(Modifier.height(20.dp))
            Text(stringResource(R.string.settings_backup), style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.settings_backup_hint),
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(Modifier.height(8.dp))
            Row {
                OutlinedButton(onClick = { exportDialog = true }) {
                    Text(stringResource(R.string.settings_backup_export))
                }
                Spacer(Modifier.width(12.dp))
                OutlinedButton(onClick = { importPicker.launch(arrayOf("application/json", "text/plain", "*/*")) }) {
                    Text(stringResource(R.string.settings_backup_import))
                }
            }

            Spacer(Modifier.height(20.dp))
            Text(stringResource(R.string.settings_tools), style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = onOverview, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.overview_title))
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = onPermissions, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.permissions_title))
            }

            Spacer(Modifier.height(24.dp))
            Text(stringResource(R.string.settings_about), style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(24.dp))
            Text("Diagnostics", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(4.dp))
            Text(
                "What the tunnel did last: route decisions, DNS answers, dial failures.",
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(Modifier.height(8.dp))
            Row {
                OutlinedButton(onClick = { showLog = true }) { Text("View log") }
                Spacer(Modifier.width(12.dp))
                OutlinedButton(
                    onClick = {
                        TunnelLog.clear()
                        Toast.makeText(context, "Log cleared", Toast.LENGTH_SHORT).show()
                    }
                ) { Text("Clear") }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = {
                    if (testing) return@OutlinedButton
                    testing = true
                    selfTest = null
                    scope.launch {
                        val result = withContext(Dispatchers.IO) { runDnsSelfTest() }
                        selfTest = result
                        testing = false
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (testing) "DNS self-test running…" else "DNS self-test") }
            Spacer(Modifier.height(24.dp))
        }
        selfTest?.let { result ->
            AlertDialog(
                onDismissRequest = { selfTest = null },
                title = { Text("DNS self-test") },
                text = {
                    Text(
                        result,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState())
                    )
                },
                confirmButton = {
                    TextButton(onClick = { selfTest = null }) { Text("Close") }
                }
            )
        }
        var explainText by remember { mutableStateOf<String?>(null) }
        if (showLog) {
            TunnelLogDialog(
                dump = TunnelLog.dump(),
                onExplain = { line ->
                    val flow = parseLogLineForExplain(line)
                    val snap = HamsafarVpnService.active?.snapshot()
                    explainText = when {
                        flow == null -> "Tap a `decide` or `up-connect` line to explain it.\n\n$line"
                        snap == null -> "Start the tunnel so the active routing snapshot is available.\n\nParsed: $flow"
                        else -> snap.router().explainDetailed(flow).joinToString("\n")
                    }
                },
                onDismiss = { showLog = false },
                onCopy = {
                    val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                    clipboard?.setPrimaryClip(ClipData.newPlainText("Hamsafar tunnel log", it))
                    Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
                },
                onShare = { text ->
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, text)
                    context.startActivity(Intent.createChooser(send, "Share tunnel log"))
                }
            )
        }
        explainText?.let { body ->
            AlertDialog(
                onDismissRequest = { explainText = null },
                title = { Text("Explain route") },
                text = {
                    Text(
                        body,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier
                            .heightIn(max = 400.dp)
                            .verticalScroll(rememberScrollState())
                    )
                },
                confirmButton = {
                    TextButton(onClick = { explainText = null }) { Text("Close") }
                }
            )
        }

        if (exportDialog) {
            AlertDialog(
                onDismissRequest = { exportDialog = false },
                title = { Text(stringResource(R.string.settings_backup_export)) },
                text = {
                    Column {
                        Text(
                            stringResource(R.string.settings_backup_hint),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Spacer(Modifier.height(8.dp))
                        SwitchRow(
                            label = stringResource(R.string.settings_backup_include_secrets),
                            checked = exportIncludeSecrets,
                            onChange = { exportIncludeSecrets = it }
                        )
                        OutlinedTextField(
                            value = exportPassphrase,
                            onValueChange = { exportPassphrase = it },
                            label = { Text(stringResource(R.string.settings_backup_passphrase)) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            stringResource(R.string.settings_backup_passphrase_hint),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                                .format(java.util.Date())
                            exportWriter.launch("shahrah-backup-$stamp.json")
                        }
                    ) { Text(stringResource(R.string.action_save)) }
                },
                dismissButton = {
                    TextButton(onClick = { exportDialog = false }) { Text("Cancel") }
                }
            )
        }

        pendingImportText?.let { pending ->
            AlertDialog(
                onDismissRequest = {
                    pendingImportText = null
                    importError = null
                },
                title = { Text(stringResource(R.string.settings_backup_import)) },
                text = {
                    Column {
                        Text(
                            stringResource(R.string.settings_backup_encrypted),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = importPassphrase,
                            onValueChange = { importPassphrase = it },
                            label = { Text(stringResource(R.string.settings_backup_passphrase)) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth()
                        )
                        importError?.let { err ->
                            Spacer(Modifier.height(4.dp))
                            Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                val loaded = runCatching { loadForPreview(pending, importPassphrase) }
                                withContext(Dispatchers.Main) {
                                    loaded.onSuccess { (contents, preview) ->
                                        importContents = contents
                                        importPreviewText = formatPreview(preview)
                                        pendingImportText = null
                                        importError = null
                                    }.onFailure {
                                        importError = "Wrong passphrase or corrupted backup"
                                    }
                                }
                            }
                        }
                    ) { Text("Continue") }
                },
                dismissButton = {
                    TextButton(onClick = { pendingImportText = null; importError = null }) { Text("Cancel") }
                }
            )
        }

        val contentsToImport = importContents
        val previewBody = importPreviewText
        if (contentsToImport != null && previewBody != null) {
            AlertDialog(
                onDismissRequest = {
                    importContents = null
                    importPreviewText = null
                },
                title = { Text(stringResource(R.string.settings_backup_import)) },
                text = {
                    Text(
                        previewBody,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = { applyImport(contentsToImport, hamsafar.domain.ImportMode.MERGE) }
                    ) { Text("Merge") }
                },
                dismissButton = {
                    Row {
                        TextButton(onClick = { applyImport(contentsToImport, hamsafar.domain.ImportMode.REPLACE) }) {
                            Text("Replace", color = MaterialTheme.colorScheme.error)
                        }
                        TextButton(
                            onClick = {
                                importContents = null
                                importPreviewText = null
                            }
                        ) { Text("Cancel") }
                    }
                }
            )
        }
        importError?.let { err ->
            if (pendingImportText == null && importContents == null) {
                AlertDialog(
                    onDismissRequest = { importError = null },
                    title = { Text(stringResource(R.string.settings_backup_import)) },
                    text = { Text(err) },
                    confirmButton = {
                        TextButton(onClick = { importError = null }) { Text("Close") }
                    }
                )
            }
        }
    }
}

/**
 * Resolves the names that failed in v0.7.4 through the *system* resolver
 * (this app bypasses its own tunnel) and labels each answer, then makes one
 * HTTPS request so poisoning vs. routing is visible in one screen.
 */
private fun runDnsSelfTest(): String {
    val sink = hamsafar.domain.Sinkhole()
    val sb = StringBuilder()
    for (name in listOf("youtube.com", "x.com", "whatsapp.com", "google.com", "telegram.org")) {
        val ips = runCatching {
            java.net.InetAddress.getAllByName(name).map { it.hostAddress ?: "" }
        }.getOrDefault(emptyList())
        val rendered = ips.joinToString(", ") { ip ->
            val label = when {
                hamsafar.domain.net.HostResolver.isFakeIp(ip) -> "fake-IP"
                sink.isSuspect(ip) -> "suspect sinkhole"
                hamsafar.domain.Sinkhole.isPrivateOrBogon(ip) -> "private"
                else -> "real"
            }
            "$ip [$label]"
        }
        sb.append(name).append(" -> ")
            .append(if (rendered.isEmpty()) "no answer" else rendered)
            .append('\n')
    }
    val https = runCatching {
        val c = java.net.URL("https://www.gstatic.com/generate_204")
            .openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 8000
        val code = c.responseCode
        c.disconnect()
        "https://www.gstatic.com/generate_204 -> HTTP $code"
    }.getOrElse { "https self-test failed: ${it.javaClass.simpleName}: ${it.message}" }
    sb.append(https)
    return sb.toString()
}

/**
 * Parses a `decide`/`up-connect`/`flow-close` log line back into a [FlowInfo]
 * so the Explain dialog can re-run routing evaluation for that flow.
 * Returns null when the line carries no usable target.
 */
private fun parseLogLineForExplain(line: String): hamsafar.domain.FlowInfo? {
    fun after(token: String): String? =
        line.substringAfter(token, "").takeIf { it.isNotEmpty() }?.substringBefore(' ')
            ?: null
    val dst = after("dst=")
    val target = after("target=")
    val domainField = after("domain=")?.takeIf { it != "-" && it != "none" }
    val uidPkg = after("uid=")
    var host: String? = domainField
    var port = 443
    if (host == null && target != null) {
        host = target.substringBeforeLast(':', target)
        port = target.substringAfterLast(':', "443").toIntOrNull() ?: 443
    }
    var ip = ""
    if (dst != null) {
        ip = dst.substringBeforeLast(':', dst)
        port = dst.substringAfterLast(':', "$port").toIntOrNull() ?: port
    }
    if (host == null && target == null && ip.isEmpty()) return null
    if (host == null && hamsafar.domain.net.HostResolver.isIpLiteral(ip)) host = null
    val pkg = uidPkg?.takeIf { it.contains('.') }
    return hamsafar.domain.FlowInfo(
        protocol = hamsafar.domain.FlowInfo.Protocol.TCP,
        srcIp = "192.0.2.1",
        dstIp = ip,
        srcPort = 0,
        dstPort = port,
        uid = -1,
        packageName = pkg,
        domain = host?.lowercase()
    )
}

@Composable
private fun TunnelLogDialog(
    dump: String,
    onExplain: (String) -> Unit,
    onDismiss: () -> Unit,
    onCopy: (String) -> Unit,
    onShare: (String) -> Unit
) {
    val text = dump.ifEmpty { "(log is empty — start the tunnel first)" }
    val lines = remember(dump) { dump.lines().takeLast(1500) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Tunnel log — tap a decide/up-connect line to explain") },
        text = {
            LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                items(lines.size) { i ->
                    Text(
                        lines[i],
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onExplain(lines[i]) }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onCopy(text) }) { Text("Copy") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { onShare(text) }) { Text("Share") }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        }
    )
}

@Composable
private fun FilterChipButton(label: String, selected: Boolean, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer
            else androidx.compose.ui.graphics.Color.Transparent,
            contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
            else MaterialTheme.colorScheme.onSurface
        )
    ) { Text(label) }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
