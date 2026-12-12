package hamsafar.app.ui

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.AlertDialog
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
import hamsafar.domain.AppSettings
import hamsafar.domain.DomainMatcher
import hamsafar.domain.EntryValidator
import hamsafar.domain.FlowInfo
import hamsafar.domain.IpTarget
import hamsafar.domain.LanBypass
import hamsafar.domain.PackageName
import hamsafar.domain.PortSpec
import hamsafar.domain.ProxyProfile
import hamsafar.domain.RouteIds
import hamsafar.domain.RouteKind
import hamsafar.domain.RouteEntry
import hamsafar.domain.TunnelRoute
import hamsafar.domain.TunnelRouter
import kotlinx.coroutines.launch
import java.util.UUID
import kotlin.math.roundToInt

/**
 * The route list, evaluated top to bottom: the first enabled route whose
 * include matches (and whose excludes do not) decides the target. Long-press
 * a row to drag it; ↑/↓ move a row one step.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoutesScreen(
    onBack: () -> Unit,
    onEditRoute: (String) -> Unit,
    onOpenProxies: () -> Unit,
    onOpenOverview: () -> Unit
) {
    val context = LocalContext.current
    val container = (context.applicationContext as HamsafarApp).container
    val routes by container.routes.observe().collectAsState(initial = emptyList())
    val proxies by container.proxies.observe().collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()

    var dragging by remember { mutableStateOf<Int?>(null) }
    var dragOffset by remember { mutableStateOf(0f) }
    val rowHeightPx = with(androidx.compose.ui.platform.LocalDensity.current) { 96.dp.toPx() }
    var showNewRoute by remember { mutableStateOf(false) }

    // DIRECT/BLOCK/DEFAULT are built-in containers and always exist; proxy
    // routes are created by the user. DEFAULT is the full-include catch-all:
    // everything the other routes did not claim goes through it.
    LaunchedEffect(routes) {
        val have = routes.map { it.id }.toSet()
        if (RouteIds.DIRECT !in have) {
            container.routes.upsert(TunnelRoute(RouteIds.DIRECT, RouteKind.DIRECT))
        }
        if (RouteIds.BLOCK !in have) {
            container.routes.upsert(TunnelRoute(RouteIds.BLOCK, RouteKind.BLOCK))
        }
        if (RouteIds.DEFAULT !in have) {
            container.routes.upsert(
                TunnelRoute(RouteIds.DEFAULT, RouteKind.DIRECT, fullInclude = true)
            )
        }
    }

    fun move(from: Int, to: Int) {
        if (from == to || from !in routes.indices || to !in routes.indices) return
        val list = routes.toMutableList()
        val item = list.removeAt(from)
        list.add(to, item)
        scope.launch { container.routes.replaceAll(list) }
    }

    Scaffold(
        topBar = { HamsafarTopBar(stringResource(R.string.routes_title), onBack) },
        floatingActionButton = {
            FloatingActionButton(onClick = { showNewRoute = true }) {
                Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.route_add))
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
                stringResource(R.string.routes_priority_hint),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(vertical = 8.dp)
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onOpenProxies) {
                    Text(stringResource(R.string.proxies_title))
                }
                TextButton(onClick = onOpenOverview) {
                    Text(stringResource(R.string.overview_title))
                }
            }
            if (routes.isEmpty()) {
                Text(stringResource(R.string.routes_empty), modifier = Modifier.padding(top = 24.dp))
            } else {
                LazyColumn {
                    itemsIndexed(routes, key = { _, r -> r.id }) { index, route ->
                        val isDragging = dragging == index
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(96.dp)
                                .zIndex(if (isDragging) 1f else 0f)
                                .graphicsLayer { translationY = if (isDragging) dragOffset else 0f }
                                .clickable { onEditRoute(route.id) }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Filled.Menu,
                                contentDescription = stringResource(R.string.routes_priority_hint),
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
                                Text(
                                    routeTitle(route, proxies),
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    if (route.fullInclude) {
                                        routeTargetLabel(route, proxies) + " · " +
                                            stringResource(R.string.route_full_include) +
                                            " · " + stringResource(R.string.route_exclude) + ": " + route.excludes.size
                                    } else {
                                        routeTargetLabel(route, proxies) + " · " +
                                            stringResource(R.string.route_include) + ": " + route.includes.size +
                                            " · " + stringResource(R.string.route_exclude) + ": " + route.excludes.size
                                    },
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

    if (showNewRoute) {
        NewRouteDialog(
            proxies = proxies,
            onDismiss = { showNewRoute = false },
            onCreate = { route ->
                showNewRoute = false
                scope.launch {
                    container.routes.upsert(route)
                    onEditRoute(route.id)
                }
            }
        )
    }
}

/** Route display name: user name, else the proxy it targets, else DIRECT/BLOCK. */
@Composable
internal fun routeTitle(route: TunnelRoute, proxies: List<ProxyProfile>): String =
    UiFormat.routeTitle(route, proxies)
        ?: if (route.fullInclude) stringResource(R.string.route_default_title) else route.id

/** Where this route sends traffic, localized. */
@Composable
internal fun routeTargetLabel(route: TunnelRoute, proxies: List<ProxyProfile>): String = when (route.kind) {
    RouteKind.DIRECT -> stringResource(R.string.route_builtin_direct)
    RouteKind.BLOCK -> stringResource(R.string.route_builtin_block)
    RouteKind.PROXY -> proxies.firstOrNull { it.id == route.target }?.name
        ?: route.target.takeIf { it.isNotBlank() } ?: "?"
}

/**
 * Name + target for a new route. Target is a proxy, or DIRECT/BLOCK. The rule
 * starts with no entries, which matches nothing until the user adds one.
 */
@Composable
private fun NewRouteDialog(
    proxies: List<ProxyProfile>,
    onDismiss: () -> Unit,
    onCreate: (TunnelRoute) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var targetKind by remember { mutableStateOf(RouteKind.PROXY) }
    var proxyId by remember { mutableStateOf(proxies.firstOrNull()?.id) }
    var expanded by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val errName = stringResource(R.string.route_name_required)
    val errProxy = stringResource(R.string.route_proxy_required)

    fun targetName(): String = when (targetKind) {
        RouteKind.DIRECT -> "DIRECT"
        RouteKind.BLOCK -> "BLOCK"
        RouteKind.PROXY -> proxies.firstOrNull { it.id == proxyId }?.name ?: "?"
    }
    val directLabel = stringResource(R.string.route_builtin_direct)
    val blockLabel = stringResource(R.string.route_builtin_block)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.route_new_title)) },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.route_name_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(12.dp))
                Box {
                    OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.route_target_label) + ": " + targetName())
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        proxies.forEach { p ->
                            DropdownMenuItem(
                                text = { Text(p.name) },
                                onClick = { targetKind = RouteKind.PROXY; proxyId = p.id; expanded = false }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(directLabel) },
                            onClick = { targetKind = RouteKind.DIRECT; expanded = false }
                        )
                        DropdownMenuItem(
                            text = { Text(blockLabel) },
                            onClick = { targetKind = RouteKind.BLOCK; expanded = false }
                        )
                    }
                }
                error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (name.isBlank()) {
                    error = errName
                    return@TextButton
                }
                val target = when (targetKind) {
                    RouteKind.DIRECT -> RouteIds.DIRECT
                    RouteKind.BLOCK -> RouteIds.BLOCK
                    RouteKind.PROXY -> proxyId
                }
                if (target == null) {
                    error = errProxy
                    return@TextButton
                }
                onCreate(
                    TunnelRoute(
                        id = UUID.randomUUID().toString(),
                        kind = targetKind,
                        name = name.trim(),
                        target = target
                    )
                )
            }) { Text(stringResource(R.string.action_add)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}

/** Route detail: name, target, include list, exclude list. */
@Composable
fun RouteDetailScreen(routeId: String, onBack: () -> Unit, onEditProxy: (ProxyProfile) -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as HamsafarApp).container
    // Null until Room's first emission: closing on the initial empty list
    // used to bounce the screen straight back.
    val loadedRoutes by container.routes.observe().collectAsState(initial = null)
    val proxies by container.proxies.observe().collectAsState(initial = emptyList())
    val globals by container.globalExclusions.observe().collectAsState(initial = emptyList())
    val settings by container.settings.settings.collectAsState(initial = AppSettings())
    val scope = rememberCoroutineScope()
    val routes = loadedRoutes.orEmpty()
    val route = routes.firstOrNull { it.id == routeId }
    val lanBypass = settings.lanBypass
    val defaultAction = settings.defaultAction()
    // Compiling every route entry (IP/CIDR/port parsing) is the expensive part;
    // this screen recomposes on every keystroke, so keep it out of composition.
    val shadowed = remember(routes, globals, lanBypass, defaultAction) {
        TunnelRouter(
            routes = routes,
            globalExclusions = globals + if (lanBypass) LanBypass.entries() else emptyList(),
            defaultAction = defaultAction
        ).shadowedIncludeIds()
    }
    // v0.7.15: shared apps/domains with other routes, computed once per data
    // change (same remember keys as `shadowed`), shown as a hint under the
    // exclusion picker. Purely informational — routing is not affected.
    val overlapsOfRoute = remember(routes, globals, lanBypass, defaultAction) {
        TunnelRouter(
            routes = routes,
            globalExclusions = globals + if (lanBypass) LanBypass.entries() else emptyList(),
            defaultAction = defaultAction
        ).overlaps().filter { routeId in it.routeIds }
    }
    val cycleCount = remember(routes) {
        TunnelRouter(
            routes = routes,
            globalExclusions = emptyList(),
            defaultAction = defaultAction
        ).exclusionCycles().count { it.routeA == routeId || it.routeB == routeId }
    }

    var editing by remember { mutableStateOf<Pair<Boolean, RouteEntry?>?>(null) } // (isExclude, entry)
    var showExcludeRoutes by remember { mutableStateOf(false) }
    var nameText by remember(routeId) { mutableStateOf<String?>(null) }
    var targetExpanded by remember { mutableStateOf(false) }
    var fallbackExpanded by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    if (route == null && loadedRoutes == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            androidx.compose.material3.CircularProgressIndicator()
        }
        return
    }
    if (route == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val name = nameText ?: route.name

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
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { nameText = it },
                    label = { Text(stringResource(R.string.route_name_label)) },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                if (nameText != null && name.trim() != route.name) {
                    TextButton(onClick = {
                        scope.launch {
                            container.routes.upsert(route.copy(name = name.trim()))
                            nameText = null
                        }
                    }) { Text(stringResource(R.string.action_save)) }
                }
            }

            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.route_target_label), style = MaterialTheme.typography.titleSmall)
            Box {
                OutlinedButton(onClick = { targetExpanded = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(routeTargetLabel(route, proxies))
                }
                DropdownMenu(expanded = targetExpanded, onDismissRequest = { targetExpanded = false }) {
                    proxies.forEach { p ->
                        DropdownMenuItem(text = { Text(p.name) }, onClick = {
                            targetExpanded = false
                            scope.launch {
                                container.routes.upsert(
                                    route.copy(kind = RouteKind.PROXY, target = p.id)
                                )
                            }
                        })
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.route_builtin_direct)) },
                        onClick = {
                            targetExpanded = false
                            scope.launch {
                                container.routes.upsert(
                                    route.copy(kind = RouteKind.DIRECT, target = RouteIds.DIRECT)
                                )
                            }
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.route_builtin_block)) },
                        onClick = {
                            targetExpanded = false
                            scope.launch {
                                container.routes.upsert(
                                    route.copy(kind = RouteKind.BLOCK, target = RouteIds.BLOCK)
                                )
                            }
                        }
                    )
                }
            }

            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.route_full_include),
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        stringResource(R.string.route_full_include_hint),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Switch(
                    checked = route.fullInclude,
                    onCheckedChange = { on ->
                        scope.launch {
                            container.routes.upsert(route.copy(fullInclude = on))
                        }
                    }
                )
            }

            Spacer(Modifier.height(12.dp))
            // Route isolation (v0.7.15): live references to other routes,
            // never copies of their rules. Built-in DIRECT/BLOCK pseudo-
            // routes are not selectable.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.route_exclude_routes),
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        stringResource(R.string.route_exclude_routes_hint),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                OutlinedButton(onClick = { showExcludeRoutes = true }) {
                    Text(stringResource(R.string.route_exclude_routes_count, route.excludedRouteIds.size))
                }
            }
            if (route.excludedRouteIds.isNotEmpty()) {
                val names = routes
                    .filter { it.id in route.excludedRouteIds }
                    .map { it.name.ifBlank { it.id } }
                if (names.isNotEmpty()) {
                    Text(
                        names.joinToString(", "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (showExcludeRoutes) {
                RouteExclusionPickerDialog(
                    route = route,
                    routes = routes,
                    onDismiss = { showExcludeRoutes = false },
                    onConfirm = { selected ->
                        showExcludeRoutes = false
                        scope.launch {
                            container.routes.upsert(route.copy(excludedRouteIds = selected))
                        }
                    }
                )
            }
            if (overlapsOfRoute.isNotEmpty() || cycleCount > 0) {
                Spacer(Modifier.height(4.dp))
                val shared = overlapsOfRoute.size
                Text(
                    stringResource(
                        if (cycleCount > 0) R.string.route_shared_cycle
                        else R.string.route_shared_hint,
                        shared, cycleCount
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary
                )
            }

            if (route.kind == RouteKind.PROXY) {
                val profile = proxies.firstOrNull { it.id == route.target }
                Spacer(Modifier.height(12.dp))
                if (profile == null) {
                    Text(
                        stringResource(R.string.route_target_missing),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                } else {
                    Text(
                        "${profile.type.name} ${profile.host}:${profile.port}",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (profile.host == "127.0.0.1" || profile.host == "localhost") {
                        Text(
                            stringResource(R.string.ping_localhost_hint),
                            style = MaterialTheme.typography.bodySmall
                        )
                        // A local proxy is fed by another app (V2rayNG etc.);
                        // that app's own uplink traffic must stay outside the
                        // tunnel or it re-enters this proxy in a loop.
                        Text(
                            stringResource(R.string.route_loopback_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                    OutlinedButton(
                        onClick = { onEditProxy(profile) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                    ) { Text(stringResource(R.string.route_edit_proxy)) }
                }
            }

            if (route.kind == RouteKind.PROXY) {
                Spacer(Modifier.height(16.dp))
                Text(
                    stringResource(R.string.route_fallback_label),
                    style = MaterialTheme.typography.titleSmall
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(R.string.route_fallback_hint),
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(8.dp))
                val fallbackName = proxies.firstOrNull { it.id == route.fallbackTarget }?.name
                Box {
                    OutlinedButton(
                        onClick = { fallbackExpanded = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(fallbackName ?: stringResource(R.string.route_fallback_none))
                    }
                    DropdownMenu(
                        expanded = fallbackExpanded,
                        onDismissRequest = { fallbackExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.route_fallback_none)) },
                            onClick = {
                                fallbackExpanded = false
                                scope.launch {
                                    container.routes.upsert(route.copy(fallbackTarget = ""))
                                }
                            }
                        )
                        proxies.filter { it.id != route.target }.forEach { p ->
                            DropdownMenuItem(text = { Text(p.name) }, onClick = {
                                fallbackExpanded = false
                                scope.launch {
                                    container.routes.upsert(route.copy(fallbackTarget = p.id))
                                }
                            })
                        }
                    }
                }
            }

            Text(
                stringResource(R.string.route_default_hint),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(vertical = 8.dp)
            )

            if (!route.fullInclude) EntrySection(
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
                onAdd = { editing = false to null },
                shadowed = shadowed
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

            Spacer(Modifier.height(24.dp))
            OutlinedButton(
                onClick = { confirmDelete = true },
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(R.string.route_delete)) }
            Spacer(Modifier.height(32.dp))
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.route_delete_title)) },
            text = { Text(stringResource(R.string.route_delete_text)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    scope.launch {
                        container.routes.delete(route.id)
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
    entries: List<RouteEntry>,
    onToggle: (RouteEntry, Boolean) -> Unit,
    onDelete: (RouteEntry) -> Unit,
    onAdd: () -> Unit,
    shadowed: Set<String> = emptySet()
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 16.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        TextButton(onClick = onAdd) { Text(stringResource(R.string.action_add)) }
    }
    if (entries.isEmpty()) {
        Text(empty, style = MaterialTheme.typography.bodySmall)
    } else {
        // v0.7.15 freeze fix: label resolution runs off the main thread;
        // until it lands, entries show package names (identity, not label).
        val res = LocalContext.current.resources
        val context = LocalContext.current
        var appName by remember { mutableStateOf<(String) -> String>({ it }) }
        LaunchedEffect(context) { appName = appNameResolver(context) }
        val more = remember(res) { { head: String, n: Int -> res.getString(R.string.route_apps_more, head, n) } }
        entries.forEach { entry ->
            // Stable key per entry (v0.7.15): toggles during recomposition
            // reuse the same node instead of re-keying by position.
            androidx.compose.runtime.key(entry.id) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        UiFormat.entrySummary(entry, appName, moreLabel = more),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (!entry.enabled) {
                        Text(
                            stringResource(R.string.entry_disabled_short),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                    if (entry.id in shadowed) {
                        Text(
                            stringResource(R.string.entry_shadowed),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary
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
}

/**
 * Editor for one include/exclude entry. Pasting several lines into exactly
 * one of the domain/target/port fields creates one entry per line, which is
 * how bulk paste is expected to behave; everything else becomes one entry.
 */
@Composable
fun EntryEditorDialog(
    initial: RouteEntry?,
    onDismiss: () -> Unit,
    onConfirm: (List<RouteEntry>) -> Unit
) {
    var domainsText by remember { mutableStateOf(initial?.domains?.joinToString("\n") ?: "") }
    var targetsText by remember { mutableStateOf(initial?.targets?.joinToString("\n") ?: "") }
    var portsText by remember { mutableStateOf(initial?.ports?.joinToString(",") ?: "") }
    var apps by remember { mutableStateOf(initial?.apps?.toSet() ?: emptySet()) }
    var tcp by remember { mutableStateOf(initial?.protocols?.contains(FlowInfo.Protocol.TCP) == true) }
    var udp by remember { mutableStateOf(initial?.protocols?.contains(FlowInfo.Protocol.UDP) == true) }
    var pickerOpen by remember { mutableStateOf(false) }
    var errors by remember { mutableStateOf(emptyList<String>()) }

    val context = LocalContext.current
    var appName by remember { mutableStateOf<(String) -> String>({ it }) }
    LaunchedEffect(context) { appName = appNameResolver(context) }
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
                        if (apps.isEmpty()) {
                            stringResource(R.string.route_apps_count, 0)
                        } else {
                            apps.sortedBy { appName(it) }.joinToString(", ") { appName(it) }
                        },
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall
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
                val base = RouteEntry(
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

/**
 * Multi-select of the OTHER routes a route must not claim (v0.7.15).
 * The selection is stored as ids only; the rules stay where they are, so
 * editing route B later changes what A excludes automatically. DIRECT and
 * BLOCK pseudo-routes are not listed.
 */
@Composable
private fun RouteExclusionPickerDialog(
    route: TunnelRoute,
    routes: List<TunnelRoute>,
    onDismiss: () -> Unit,
    onConfirm: (Set<String>) -> Unit
) {
    val candidates = routes.filter { it.id != route.id && !it.isPseudo }
    // Kept as an immutable set: mutating the set in place would change the
    // state object without a state write, so checkboxes would not redraw.
    var selected by remember(route.id) {
        mutableStateOf(
            route.excludedRouteIds.filter { id -> candidates.any { it.id == id } }.toSet()
        )
    }
    val toggle: (String) -> Unit = { id ->
        selected = if (id in selected) selected - id else selected + id
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.route_exclude_routes)) },
        text = {
            if (candidates.isEmpty()) {
                Text(stringResource(R.string.route_exclude_routes_empty))
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                    itemsIndexed(candidates, key = { _, r -> r.id }) { _, other ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { toggle(other.id) }
                                .padding(vertical = 8.dp)
                        ) {
                            Checkbox(
                                checked = other.id in selected,
                                onCheckedChange = { toggle(other.id) }
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                other.name.ifBlank { other.id },
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(selected) }) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}
