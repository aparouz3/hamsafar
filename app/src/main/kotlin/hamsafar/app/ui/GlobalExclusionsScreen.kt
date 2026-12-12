package hamsafar.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.unit.dp
import hamsafar.app.HamsafarApp
import hamsafar.app.R
import hamsafar.domain.AppSettings
import hamsafar.domain.LanBypass
import hamsafar.domain.OverviewScope
import hamsafar.domain.RouteEntry
import hamsafar.domain.TunnelRouter
import kotlinx.coroutines.launch

/**
 * Exclusions that apply to the whole tunnel: matching traffic goes DIRECT
 * and never reaches any proxy. App-only entries are pushed to
 * `addDisallowedApplication`, so those flows never enter the TUN at all.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlobalExclusionsScreen(onBack: () -> Unit, onReconnect: () -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as HamsafarApp).container
    val entries by container.globalExclusions.observe().collectAsState(initial = emptyList())
    val settings by container.settings.settings.collectAsState(initial = AppSettings())
    val scope = rememberCoroutineScope()

    var editorOpen by remember { mutableStateOf(false) }
    var reconnectPrompt by remember { mutableStateOf(false) }
    val res = context.resources
    // v0.7.15 freeze fix: resolution is a PackageManager-wide pass, so it
    // runs off the main thread (see InstalledApps.appNameResolver). Until
    // the map arrives, entries show package names (identity, not label).
    var appName by remember { mutableStateOf<(String) -> String>({ it }) }
    LaunchedEffect(context) { appName = appNameResolver(context) }
    val more = remember(res) { { head: String, n: Int -> res.getString(R.string.route_apps_more, head, n) } }

    fun save(list: List<RouteEntry>) {
        scope.launch {
            container.globalExclusions.replaceAll(list)
            reconnectPrompt = true
        }
    }

    Scaffold(topBar = { HamsafarTopBar(stringResource(R.string.global_title), onBack) }) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            Text(
                stringResource(R.string.global_help),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(vertical = 8.dp)
            )
            if (entries.isEmpty()) {
                Text(stringResource(R.string.global_empty), style = MaterialTheme.typography.bodySmall)
            } else {
                entries.forEach { entry ->
                    androidx.compose.runtime.key(entry.id) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(UiFormat.entrySummary(entry, appName, moreLabel = more))
                            if (!entry.enabled) {
                                Text(
                                    stringResource(R.string.entry_disabled_short),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                        Switch(
                            checked = entry.enabled,
                            onCheckedChange = { on ->
                                save(entries.map { if (it.id == entry.id) it.copy(enabled = on) else it })
                            }
                        )
                        IconButton(onClick = { save(entries.filter { it.id != entry.id }) }) {
                            Icon(
                                Icons.Filled.Delete,
                                contentDescription = stringResource(R.string.action_delete)
                            )
                        }
                    }
                    HorizontalDivider()
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Button(onClick = { editorOpen = true }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.global_add))
            }

            Spacer(Modifier.height(24.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.global_lan_bypass), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.global_lan_desc), style = MaterialTheme.typography.bodySmall)
                }
                Switch(
                    checked = settings.lanBypass,
                    onCheckedChange = { v -> scope.launch { container.settings.update { it.copy(lanBypass = v) } } }
                )
            }
            if (settings.lanBypass) {
                LanBypass.RANGES.forEach { range ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
                        Text(range, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Text(
                            stringResource(R.string.global_lan_locked),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }
            Spacer(Modifier.height(32.dp))
        }
    }

    if (editorOpen) {
        EntryEditorDialog(
            initial = null,
            onDismiss = { editorOpen = false },
            onConfirm = { newEntries ->
                save(entries + newEntries)
                editorOpen = false
            }
        )
    }

    if (reconnectPrompt) {
        AlertDialog(
            onDismissRequest = { reconnectPrompt = false },
            title = { Text(stringResource(R.string.reconnect_title)) },
            text = { Text(stringResource(R.string.reconnect_text)) },
            confirmButton = {
                TextButton(onClick = { reconnectPrompt = false; onReconnect() }) {
                    Text(stringResource(R.string.action_reconnect))
                }
            },
            dismissButton = {
                TextButton(onClick = { reconnectPrompt = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

/** Read-only dump of every route in evaluation order, for debugging. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OverviewScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as HamsafarApp).container
    val routes by container.routes.observe().collectAsState(initial = emptyList())
    val globals by container.globalExclusions.observe().collectAsState(initial = emptyList())
    val proxies by container.proxies.observe().collectAsState(initial = emptyList())
    val settings by container.settings.settings.collectAsState(initial = AppSettings())
    val res = context.resources
    // v0.7.15 freeze fix: resolution is a PackageManager-wide pass, so it
    // runs off the main thread (see InstalledApps.appNameResolver). Until
    // the map arrives, entries show package names (identity, not label).
    var appName by remember { mutableStateOf<(String) -> String>({ it }) }
    LaunchedEffect(context) { appName = appNameResolver(context) }
    val more = remember(res) { { head: String, n: Int -> res.getString(R.string.route_apps_more, head, n) } }

    val lanBypass = settings.lanBypass
    val defaultAction = settings.defaultAction()
    val (router, shadowed) = remember(routes, globals, lanBypass, defaultAction) {
        val r = TunnelRouter(
            routes = routes,
            globalExclusions = globals + if (lanBypass) LanBypass.entries() else emptyList(),
            defaultAction = defaultAction
        )
        r to r.shadowedIncludeIds()
    }
    val titles = routes.associate { it.id to routeTitle(it, proxies) }

    Scaffold(topBar = { HamsafarTopBar(stringResource(R.string.overview_title), onBack) }) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            var lastRoute: String? = null
            for (row in router.overview()) {
                val scopeLabel = when (row.scope) {
                    OverviewScope.GLOBAL -> stringResource(R.string.overview_global)
                    OverviewScope.INCLUDE -> stringResource(R.string.overview_include)
                    OverviewScope.EXCLUDE -> stringResource(R.string.overview_exclude)
                    OverviewScope.FULL -> stringResource(R.string.overview_full)
                    OverviewScope.DEFAULT -> stringResource(R.string.overview_default)
                }
                if (row.routeId != lastRoute || row.scope == OverviewScope.DEFAULT) {
                    lastRoute = row.routeId
                    Text(
                        (row.routeId?.let { titles[it] ?: it } ?: "") +
                            if (row.routeId == null) scopeLabel else " · " + scopeLabel,
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                }
                val entry = row.entry
                if (entry != null) {
                    Text("• " + UiFormat.entrySummary(entry, appName, moreLabel = more))
                    if (entry.id in shadowed) {
                        Text(
                            stringResource(R.string.entry_shadowed),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                }
            }
            Spacer(Modifier.height(32.dp))
        }
    }
}

