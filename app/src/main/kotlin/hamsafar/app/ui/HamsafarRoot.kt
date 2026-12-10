package hamsafar.app.ui

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import hamsafar.app.HamsafarApp
import hamsafar.app.R
import hamsafar.app.data.referencedProxyIds
import hamsafar.app.vpn.VpnStatus
import hamsafar.domain.AppSettings
import hamsafar.domain.DefaultRoute
import hamsafar.domain.DnsMode
import hamsafar.domain.FlowInfo
import hamsafar.domain.ProxyProfile
import hamsafar.domain.ProxyType
import hamsafar.domain.RouteDecision
import hamsafar.domain.RoutingRule
import hamsafar.domain.RuleValidator
import kotlinx.coroutines.launch
import java.util.UUID

// ---------------------------------------------------------------- navigation

private sealed interface Screen {
    data object Home : Screen
    data object Proxies : Screen
    data class ProxyEdit(val profile: ProxyProfile?) : Screen
    data object Rules : Screen
    data class RuleEdit(val rule: RoutingRule?) : Screen
    data object Settings : Screen
}

@Composable
fun HamsafarRoot(onToggleVpn: () -> Unit) {
    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
    when (val s = screen) {
        Screen.Home -> HomeScreen(
            onProxies = { screen = Screen.Proxies },
            onRules = { screen = Screen.Rules },
            onSettings = { screen = Screen.Settings },
            onToggleVpn = onToggleVpn
        )

        Screen.Proxies -> ProxiesScreen(
            onBack = { screen = Screen.Home },
            onEdit = { screen = Screen.ProxyEdit(it) }
        )

        is Screen.ProxyEdit -> ProxyEditScreen(
            initial = s.profile,
            onBack = { screen = Screen.Proxies }
        )

        Screen.Rules -> RulesScreen(
            onBack = { screen = Screen.Home },
            onEdit = { screen = Screen.RuleEdit(it) }
        )

        is Screen.RuleEdit -> RuleEditScreen(
            initial = s.rule,
            onBack = { screen = Screen.Rules }
        )

        Screen.Settings -> SettingsScreen(onBack = { screen = Screen.Home })
    }
}

// -------------------------------------------------------------------- home

@Composable
private fun HomeScreen(
    onProxies: () -> Unit,
    onRules: () -> Unit,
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
        topBar = { TopBar(stringResource(R.string.app_name)) },
        floatingActionButton = {
            FloatingActionButton(onClick = onToggleVpn) {
                Icon(
                    if (isRunning) Icons.Filled.Close
                    else Icons.Filled.PlayArrow,
                    contentDescription = stringResource(
                        if (isRunning) R.string.vpn_disconnect else R.string.vpn_connect
                    )
                )
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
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
            OutlinedButton(onClick = onProxies, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.nav_proxies))
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = onRules, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.nav_rules))
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = onSettings, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.nav_settings))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TopBar(title: String, onBack: (() -> Unit)? = null) {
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

// ------------------------------------------------------------------ proxies

@Composable
private fun ProxiesScreen(onBack: () -> Unit, onEdit: (ProxyProfile?) -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as HamsafarApp).container
    val proxies by container.proxies.observe().collectAsState(initial = emptyList())
    val rules by container.rules.observe().collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    val referenced = rules.referencedProxyIds()
    var pendingDeleteId by remember { mutableStateOf<String?>(null) }

    Scaffold(
        topBar = { TopBar(stringResource(R.string.nav_proxies), onBack) },
        floatingActionButton = {
            FloatingActionButton(onClick = { onEdit(null) }) {
                Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.proxy_add))
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
        ) {
            if (proxies.isEmpty()) {
                Text(
                    stringResource(R.string.proxy_empty),
                    modifier = Modifier.padding(top = 24.dp)
                )
            } else {
                LazyColumn {
                    items(proxies, key = { it.id }) { profile ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onEdit(profile) }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(profile.name, style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "${profile.type.name} ${profile.host}:${profile.port}" +
                                        if (profile.username != null)
                                            " · ${profile.username}" else "",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            Switch(
                                checked = profile.enabled,
                                onCheckedChange = { enabled ->
                                    scope.launch { container.proxies.upsert(profile.copy(enabled = enabled)) }
                                }
                            )
                            IconButton(onClick = { pendingDeleteId = profile.id }) {
                                Icon(
                                    Icons.Filled.Delete,
                                    contentDescription = stringResource(R.string.proxy_delete)
                                )
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }

    pendingDeleteId?.let { id ->
        val inUse = id in referenced
        AlertDialog(
            onDismissRequest = { pendingDeleteId = null },
            title = { Text(stringResource(R.string.proxy_delete_title)) },
            text = {
                Text(
                    stringResource(
                        if (inUse) R.string.proxy_delete_in_use else R.string.proxy_delete_confirm
                    )
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !inUse,
                    onClick = {
                        scope.launch { container.proxies.delete(id) }
                        pendingDeleteId = null
                    }
                ) { Text(stringResource(R.string.action_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteId = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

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
    var expanded by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    Scaffold(topBar = { TopBar(stringResource(R.string.proxy_edit_title), onBack) }) { padding ->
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
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            error?.let {
                Spacer(Modifier.height(12.dp))
                Text(it, color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = {
                    val portNum = port.toIntOrNull()
                    when {
                        name.isBlank() -> error = "Name is required"
                        host.isBlank() -> error = "Host is required"
                        portNum == null || portNum !in 1..65535 -> error = "Port must be 1-65535"
                        else -> {
                            val profile = ProxyProfile(
                                id = initial?.id ?: UUID.randomUUID().toString(),
                                name = name.trim(),
                                type = type,
                                host = host.trim(),
                                port = portNum,
                                username = username.takeIf { it.isNotBlank() },
                                password = password.takeIf { it.isNotEmpty() },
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
        }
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

// -------------------------------------------------------------------- rules

@Composable
private fun RulesScreen(onBack: () -> Unit, onEdit: (RoutingRule?) -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as HamsafarApp).container
    val rules by container.rules.observe().collectAsState(initial = emptyList())
    val proxies by container.proxies.observe().collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()

    fun actionLabel(action: RouteDecision): String = when (action) {
        RouteDecision.Direct -> "DIRECT"
        RouteDecision.Block -> "BLOCK"
        is RouteDecision.Proxy ->
            proxies.firstOrNull { it.id == action.profileId }?.name ?: action.profileId
    }

    Scaffold(
        topBar = { TopBar(stringResource(R.string.nav_rules), onBack) },
        floatingActionButton = {
            FloatingActionButton(onClick = { onEdit(null) }) {
                Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.rule_add))
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
        ) {
            if (rules.isEmpty()) {
                Text(
                    stringResource(R.string.rule_empty),
                    modifier = Modifier.padding(top = 24.dp)
                )
            } else {
                LazyColumn {
                    items(rules, key = { it.id }) { rule ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onEdit(rule) }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(actionLabel(rule.action), style = MaterialTheme.typography.titleMedium)
                                val cond = ruleSummary(rule)
                                if (cond.isNotEmpty()) {
                                    Text(cond, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            Switch(
                                checked = rule.enabled,
                                onCheckedChange = { enabled ->
                                    scope.launch {
                                        container.rules.upsert(rule.copy(enabled = enabled))
                                    }
                                }
                            )
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

private fun ruleSummary(rule: RoutingRule): String {
    val parts = mutableListOf<String>()
    if (rule.domains.isNotEmpty()) parts += rule.domains.joinToString(", ")
    if (rule.ipCidrs.isNotEmpty()) parts += rule.ipCidrs.joinToString(", ")
    if (rule.ports.isNotEmpty()) parts += ":" + rule.ports.joinToString(",")
    if (rule.protocols.isNotEmpty()) parts += rule.protocols.joinToString("+") { it.name }
    if (rule.apps.isNotEmpty()) parts += "${rule.apps.size} app(s)"
    return parts.joinToString(" · ")
}

@Composable
private fun RuleEditScreen(initial: RoutingRule?, onBack: () -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as HamsafarApp).container
    val scope = rememberCoroutineScope()
    val proxies by container.proxies.observe().collectAsState(initial = emptyList())
    var error by remember { mutableStateOf<String?>(null) }

    var domainsText by remember { mutableStateOf(initial?.domains?.joinToString("\n") ?: "") }
    var cidrsText by remember { mutableStateOf(initial?.ipCidrs?.joinToString("\n") ?: "") }
    var portsText by remember { mutableStateOf(initial?.ports?.joinToString(",") ?: "") }
    var selectedApps by remember { mutableStateOf(initial?.apps?.toSet() ?: emptySet()) }
    var tcp by remember { mutableStateOf(initial?.protocols?.contains(FlowInfo.Protocol.TCP) ?: false) }
    var udp by remember { mutableStateOf(initial?.protocols?.contains(FlowInfo.Protocol.UDP) ?: false) }

    // action: -1 DIRECT, -2 BLOCK, >=0 proxy index
    var actionKind by remember {
        mutableStateOf(
            when (initial?.action) {
                is RouteDecision.Proxy -> 0
                RouteDecision.Block -> -2
                else -> -1
            }
        )
    }
    var selectedProxyId by remember {
        mutableStateOf(
            (initial?.action as? RouteDecision.Proxy)?.profileId
                ?: proxies.firstOrNull()?.id
        )
    }
    LaunchedEffect(proxies) {
        if (selectedProxyId == null) selectedProxyId = proxies.firstOrNull()?.id
    }
    var actionExpanded by remember { mutableStateOf(false) }

    var apps by remember { mutableStateOf<List<AppEntry>?>(null) }
    LaunchedEffect(Unit) { apps = loadInstalledApps(context) }

    Scaffold(topBar = { TopBar(stringResource(R.string.rule_edit_title), onBack) }) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            // action
            Text(stringResource(R.string.rule_action), style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(8.dp))
            Box {
                val label = when {
                    actionKind == -1 -> "DIRECT"
                    actionKind == -2 -> "BLOCK"
                    else -> proxies.firstOrNull { it.id == selectedProxyId }?.name
                        ?: stringResource(R.string.proxy_none)
                }
                OutlinedButton(onClick = { actionExpanded = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(label)
                }
                DropdownMenu(expanded = actionExpanded, onDismissRequest = { actionExpanded = false }) {
                    DropdownMenuItem(
                        text = { Text("DIRECT") },
                        onClick = { actionKind = -1; actionExpanded = false }
                    )
                    DropdownMenuItem(
                        text = { Text("BLOCK") },
                        onClick = { actionKind = -2; actionExpanded = false }
                    )
                    proxies.forEach { p ->
                        DropdownMenuItem(
                            text = { Text(p.name) },
                            onClick = {
                                actionKind = 0
                                selectedProxyId = p.id
                                actionExpanded = false
                            }
                        )
                    }
                }
            }
            if (actionKind == 0 && proxies.isEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.rule_no_proxies), color = MaterialTheme.colorScheme.error)
            }

            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.rule_domains_hint), style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(
                value = domainsText,
                onValueChange = { domainsText = it },
                label = { Text(stringResource(R.string.rule_domains)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 72.dp)
            )
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.rule_cidrs_hint), style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(
                value = cidrsText,
                onValueChange = { cidrsText = it },
                label = { Text(stringResource(R.string.rule_ip_cidrs)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 72.dp)
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = portsText,
                onValueChange = { portsText = it },
                label = { Text(stringResource(R.string.rule_ports)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = tcp, onCheckedChange = { tcp = it })
                Text("TCP")
                Spacer(Modifier.width(16.dp))
                Checkbox(checked = udp, onCheckedChange = { udp = it })
                Text("UDP")
            }
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.rule_apps),
                style = MaterialTheme.typography.titleSmall
            )
            val loaded = apps
            if (loaded == null) {
                Text(stringResource(R.string.apps_loading))
            } else {
                loaded.forEach { app ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                selectedApps = if (app.packageName in selectedApps)
                                    selectedApps - app.packageName
                                else selectedApps + app.packageName
                            }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = app.packageName in selectedApps,
                            onCheckedChange = { checked ->
                                selectedApps = if (checked) selectedApps + app.packageName
                                else selectedApps - app.packageName
                            }
                        )
                        Column {
                            Text(app.label)
                            Text(app.packageName, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            error?.let {
                Spacer(Modifier.height(12.dp))
                Text(it, color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = {
                    val action: RouteDecision = when (actionKind) {
                        -1 -> RouteDecision.Direct
                        -2 -> RouteDecision.Block
                        else -> {
                            val pid = selectedProxyId
                            if (pid == null) {
                                error = "Choose a proxy first"
                                return@Button
                            }
                            RouteDecision.Proxy(pid)
                        }
                    }
                    val protocols = buildSet {
                        if (tcp) add(FlowInfo.Protocol.TCP)
                        if (udp) add(FlowInfo.Protocol.UDP)
                    }
                    val rule = RoutingRule(
                        id = initial?.id ?: UUID.randomUUID().toString(),
                        enabled = initial?.enabled ?: true,
                        apps = selectedApps.toList().sorted(),
                        domains = domainsText.lines().map { it.trim() }.filter { it.isNotEmpty() },
                        ipCidrs = cidrsText.lines().map { it.trim() }.filter { it.isNotEmpty() },
                        ports = portsText.split(",").map { it.trim() }.filter { it.isNotEmpty() },
                        protocols = protocols,
                        action = action
                    )
                    val issues = RuleValidator.validate(
                        listOf(rule),
                        proxies.map { it.id }.toSet()
                    )
                    if (issues.isNotEmpty()) {
                        error = issues.joinToString("\n") { "${it.field}: ${it.message}" }
                    } else {
                        scope.launch {
                            container.rules.upsert(rule)
                            onBack()
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(R.string.action_save)) }
            Spacer(Modifier.height(16.dp))
        }
    }
}

// ----------------------------------------------------------------- settings

@Composable
private fun SettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as HamsafarApp).container
    val settings by container.settings.settings.collectAsState(initial = AppSettings())
    val scope = rememberCoroutineScope()

    Scaffold(topBar = { TopBar(stringResource(R.string.nav_settings), onBack) }) { padding ->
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
            Spacer(Modifier.height(24.dp))
            Text(
                stringResource(R.string.settings_about),
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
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
