package hamsafar.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import hamsafar.app.HamsafarApp
import hamsafar.app.R
import hamsafar.domain.FlowInfo
import hamsafar.domain.PackageName
import hamsafar.domain.ProxyProfile
import hamsafar.domain.RouteIds
import hamsafar.domain.RouteKind
import hamsafar.domain.RuleEntry
import hamsafar.domain.TunnelRoute
import hamsafar.domain.EntryValidator
import hamsafar.domain.DomainMatcher
import hamsafar.domain.IpTarget
import hamsafar.domain.PortSpec
import kotlinx.coroutines.launch
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Priority list of routes: proxies plus the built-in DIRECT/BLOCK pseudo
 * routes. Long-press a row to drag it; the order is the evaluation order.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoutesScreen(
    onBack: () -> Unit,
    onEditRoute: (String) -> Unit,
    onAddProxy: () -> Unit
) {
    val context = LocalContext.current
    val container = (context.applicationContext as HamsafarApp).container
    val routes by container.routes.observe().collectAsState(initial = emptyList())
    val proxies by container.proxies.observe().collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()

    var dragging by remember { mutableStateOf<Int?>(null) }
    var dragOffset by remember { mutableStateOf(0f) }
    val rowHeightPx = with(androidx.compose.ui.platform.LocalDensity.current) { 88.dp.toPx() }

    fun move(from: Int, to: Int) {
        if (from == to || from !in routes.indices || to !in routes.indices) return
        val list = routes.toMutableList()
        val item = list.removeAt(from)
        list.add(to, item)
        scope.launch { container.routes.replaceAll(list) }
    }

    Scaffold(
        topBar = {
            HamsafarTopBar(stringResource(R.string.proxies_title), onBack)
        },
        floatingActionButton = {
            FloatingActionButton(onClick = onAddProxy) {
                Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.route_add_proxy))
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 12.dp)
        ) {
            Text(
                stringResource(R.string.route_priority_hint),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(vertical = 8.dp)
            )
            if (routes.isEmpty()) {
                Text(stringResource(R.string.proxies_empty), modifier = Modifier.padding(top = 24.dp))
            } else {
                LazyColumn {
                    items(routes, key = { it.id }) { route ->
                        val index = routes.indexOfFirst { it.id == route.id }
                        val isDragging = dragging == index
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(88.dp)
                                .zIndex(if (isDragging) 1f else 0f)
                                .graphicsLayer { translationY = if (isDragging) dragOffset else 0f }
                                .clickable { onEditRoute(route.id) }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Filled.Menu,
                                contentDescription = stringResource(R.string.route_priority_hint),
                                modifier = Modifier.pointerInput(routes, index) {
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = { dragging = index; dragOffset = 0f },
                                        onDragEnd = {
                                            val target = (index + (dragOffset / rowHeightPx).roundToInt())
                                                .coerceIn(0, routes.lastIndex)
                                            dragging = null
                                            dragOffset = 0f
                                            move(index, target)
                                        },
                                        onDragCancel = { dragging = null; dragOffset = 0f },
                                        onDrag = { change, amount ->
                                            change.consume()
                                            dragOffset += amount.y
                                        }
                                    )
                                }
                            )
                            Spacer(Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(routeTitle(route, proxies), style = MaterialTheme.typography.titleMedium)
                                Text(
                                    stringResource(R.string.route_include) + ": " + route.includes.size +
                                        " · " + stringResource(R.string.route_exclude) + ": " + route.excludes.size,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            Column {
                                TextButton(onClick = { move(index, index - 1) }, enabled = index > 0) {
                                    Text("↑")
                                }
                                TextButton(
                                    onClick = { move(index, index + 1) },
                                    enabled = index < routes.lastIndex
                                ) { Text("↓") }
                            }
                            Switch(
                                checked = route.enabled,
                                onCheckedChange = { enabled ->
                                    scope.launch { container.routes.setEnabled(route.id, enabled) }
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

@Composable
internal fun routeTitle(route: TunnelRoute, proxies: List<ProxyProfile>): String = when (route.kind) {
    RouteKind.DIRECT -> stringResource(R.string.route_builtin_direct)
    RouteKind.BLOCK -> stringResource(R.string.route_builtin_block)
    RouteKind.PROXY -> UiFormat.proxyName(route, proxies) ?: route.id
}

/** Detail: connection (for proxies), include list, exclude list. */
@Composable
fun RouteDetailScreen(routeId: String, onBack: () -> Unit, onEditProxy: (ProxyProfile) -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as HamsafarApp).container
    val routes by container.routes.observe().collectAsState(initial = emptyList())
    val proxies by container.proxies.observe().collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    val route = routes.firstOrNull { it.id == routeId }

    var editing by remember { mutableStateOf<Pair<Boolean, RuleEntry?>?>(null) } // (isExclude, entry)

    if (route == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }

    Scaffold(
        topBar = { HamsafarTopBar(routeTitle(route, proxies), onBack) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            if (route.kind == RouteKind.PROXY) {
                Text(stringResource(R.string.route_connection), style = MaterialTheme.typography.titleSmall)
                val profile = proxies.firstOrNull { it.id == route.id }
                if (profile != null) {
                    Text(
                        "${profile.type.name} ${profile.host}:${profile.port}",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                OutlinedButton(
                    onClick = { profile?.let(onEditProxy) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                ) { Text(stringResource(R.string.route_edit_proxy)) }
            }
            Text(
                stringResource(R.string.route_default_hint),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(vertical = 8.dp)
            )

            EntrySection(
                title = stringResource(R.string.route_include),
                empty = stringResource(R.string.route_include_empty),
                entries = route.includes,
                onToggle = { entry, on ->
                    scope.launch {
                        container.routes.upsert(
                            route.copy(includes = route.includes.map {
                                if (it.id == entry.id) it.copy(enabled = on) else it
                            })
                        )
                    }
                },
                onDelete = { entry ->
                    scope.launch {
                        container.routes.upsert(route.copy(includes = route.includes.filter { it.id != entry.id }))
                    }
                },
                onAdd = { editing = false to null }
            )

            EntrySection(
                title = stringResource(R.string.route_exclude),
                empty = stringResource(R.string.route_exclude_empty),
                entries = route.excludes,
                onToggle = { entry, on ->
                    scope.launch {
                        container.routes.upsert(
                            route.copy(excludes = route.excludes.map {
                                if (it.id == entry.id) it.copy(enabled = on) else it
                            })
                        )
                    }
                },
                onDelete = { entry ->
                    scope.launch {
                        container.routes.upsert(route.copy(excludes = route.excludes.filter { it.id != entry.id }))
                    }
                },
                onAdd = { editing = true to null }
            )
            Spacer(Modifier.height(32.dp))
        }
    }

    editing?.let { (isExclude, entry) ->
        EntryEditorDialog(
            initial = entry,
            onDismiss = { editing = null },
            onConfirm = { newEntries ->
                val list = if (isExclude) route.excludes else route.includes
                val updated = if (entry != null) {
                    list.map { if (it.id == entry.id) newEntries.first() else it }
                } else {
                    list + newEntries
                }
                scope.launch {
                    container.routes.upsert(
                        if (isExclude) route.copy(excludes = updated) else route.copy(includes = updated)
                    )
                }
                editing = null
            }
        )
    }
}

@Composable
private fun EntrySection(
    title: String,
    empty: String,
    entries: List<RuleEntry>,
    onToggle: (RuleEntry, Boolean) -> Unit,
    onDelete: (RuleEntry) -> Unit,
    onAdd: () -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 16.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        TextButton(onClick = onAdd) { Text(stringResource(R.string.action_add)) }
    }
    if (entries.isEmpty()) {
        Text(empty, style = MaterialTheme.typography.bodySmall)
    } else {
        val res = LocalContext.current.resources
        val appsLabel: (Int) -> String = { res.getString(R.string.rule_app_count, it) }
        entries.forEach { entry ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        UiFormat.entrySummary(entry, appsLabel),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (!entry.enabled) {
                        Text(
                            stringResource(R.string.entry_disabled_short),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
                Switch(checked = entry.enabled, onCheckedChange = { onToggle(entry, it) })
                IconButton(onClick = { onDelete(entry) }) {
                    Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.action_delete))
                }
            }
            HorizontalDivider()
        }
    }
}

/**
 * Editor for one include/exclude entry. Pasting several lines into exactly
 * one of the domain/target/port fields creates one entry per line, which is
 * how bulk paste is expected to behave; everything else becomes one entry.
 */
@Composable
fun EntryEditorDialog(
    initial: RuleEntry?,
    onDismiss: () -> Unit,
    onConfirm: (List<RuleEntry>) -> Unit
) {
    var domainsText by remember { mutableStateOf(initial?.domains?.joinToString("\n") ?: "") }
    var targetsText by remember { mutableStateOf(initial?.targets?.joinToString("\n") ?: "") }
    var portsText by remember { mutableStateOf(initial?.ports?.joinToString(",") ?: "") }
    var apps by remember { mutableStateOf(initial?.apps?.toSet() ?: emptySet()) }
    var tcp by remember { mutableStateOf(initial?.protocols?.contains(FlowInfo.Protocol.TCP) == true) }
    var udp by remember { mutableStateOf(initial?.protocols?.contains(FlowInfo.Protocol.UDP) == true) }
    var pickerOpen by remember { mutableStateOf(false) }
    var errors by remember { mutableStateOf(emptyList<String>()) }

    val errDomain = stringResource(R.string.entry_invalid_domain)
    val errTarget = stringResource(R.string.entry_invalid_target)
    val errPort = stringResource(R.string.entry_invalid_port)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.entry_editor_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = domainsText,
                    onValueChange = { domainsText = it },
                    label = { Text(stringResource(R.string.entry_field_domains)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 72.dp)
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = targetsText,
                    onValueChange = { targetsText = it },
                    label = { Text(stringResource(R.string.entry_field_targets)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 72.dp)
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = portsText,
                    onValueChange = { portsText = it },
                    label = { Text(stringResource(R.string.entry_field_ports)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                    Checkbox(checked = tcp, onCheckedChange = { tcp = it })
                    Text("TCP")
                    Spacer(Modifier.width(16.dp))
                    Checkbox(checked = udp, onCheckedChange = { udp = it })
                    Text("UDP")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.rule_apps_count, apps.size),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(onClick = { pickerOpen = true }) {
                        Text(stringResource(R.string.app_picker_choose))
                    }
                }
                errors.forEach {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val domains = lines(domainsText)
                val targets = lines(targetsText)
                val ports = portsText.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                val protocols = buildSet {
                    if (tcp) add(FlowInfo.Protocol.TCP)
                    if (udp) add(FlowInfo.Protocol.UDP)
                }
                val problems = ArrayList<String>()
                domains.filterNot(DomainMatcher::isValidPattern).forEach { problems += errDomain.format(it) }
                targets.filter { IpTarget.parse(it) == null }.forEach { problems += errTarget.format(it) }
                ports.filter { PortSpec.parseRange(it) == null }.forEach { problems += errPort.format(it) }
                apps.filterNot(PackageName::isValid).forEach { problems += it }
                if (problems.isNotEmpty()) {
                    errors = problems
                    return@TextButton
                }

                val bulk = listOf(domains, targets, ports).count { it.size > 1 } == 1
                val base = RuleEntry(
                    id = initial?.id ?: UUID.randomUUID().toString(),
                    enabled = initial?.enabled ?: true,
                    apps = apps.toList().sorted(),
                    protocols = protocols
                ).let(EntryValidator::sanitize)

                val produced = if (bulk && targets.size > 1) {
                    targets.map { base.copy(id = UUID.randomUUID().toString(), targets = listOf(it)) }
                } else if (bulk && domains.size > 1) {
                    domains.map { base.copy(id = UUID.randomUUID().toString(), domains = listOf(it)) }
                } else if (bulk && ports.size > 1) {
                    ports.map { base.copy(id = UUID.randomUUID().toString(), ports = listOf(it)) }
                } else {
                    listOf(
                        base.copy(
                            domains = domains,
                            targets = targets,
                            ports = ports
                        ).let(EntryValidator::sanitize)
                    )
                }
                onConfirm(produced)
            }) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        }
    )

    if (pickerOpen) {
        AppPickerDialog(
            initialSelected = apps,
            onDismiss = { pickerOpen = false },
            onConfirm = { picked -> apps = picked; pickerOpen = false }
        )
    }
}

private fun lines(text: String): List<String> =
    text.lines().map { it.trim() }.filter { it.isNotEmpty() }

/** Used by the routes screen when pruning proxies that lost their route. */
internal fun proxyRouteFor(profile: ProxyProfile): TunnelRoute =
    TunnelRoute(profile.id, RouteKind.PROXY)

internal val builtinIds = setOf(RouteIds.DIRECT, RouteIds.BLOCK)
