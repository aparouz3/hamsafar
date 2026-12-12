package hamsafar.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import hamsafar.app.HamsafarApp
import hamsafar.app.R
import hamsafar.app.net.PingClient
import hamsafar.app.net.SiteTest
import hamsafar.domain.AppSettings
import hamsafar.domain.PingFailure
import hamsafar.domain.PingResult
import hamsafar.domain.PingThresholds
import hamsafar.domain.ProxyProfile
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Proxy connections only. Which traffic uses which proxy is decided by the
 * routes screen; here the user adds, edits, enables and pings profiles.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProxiesScreen(
    onBack: () -> Unit,
    onEditProxy: (ProxyProfile?) -> Unit,
    onOpenRoutes: () -> Unit
) {
    val context = LocalContext.current
    val container = (context.applicationContext as HamsafarApp).container
    val proxies by container.proxies.observe().collectAsState(initial = emptyList())
    val settings by container.settings.settings.collectAsState(initial = AppSettings())
    val scope = rememberCoroutineScope()

    var results by remember { mutableStateOf(mapOf<String, PingResult>()) }
    var pinging by remember { mutableStateOf(setOf<String>()) }
    var testText by remember { mutableStateOf<String?>(null) }
    var testProfile by remember { mutableStateOf<ProxyProfile?>(null) }
    var testing by remember { mutableStateOf(false) }
    val gate = remember { Semaphore(3) }

    val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
    fun startSiteTest(profile: ProxyProfile) {
        if (testing) return
        testing = true
        testProfile = profile
        testText = ""
        scope.launch {
            val report = try {
                SiteTest.run(profile, settings) { progress ->
                    testText = "Testing $progress…"
                }
            } catch (e: Exception) {
                "selftest crashed: ${e.javaClass.simpleName}: ${e.message}"
            }
            testText = report
            testing = false
        }
    }

    fun pingProfiles(list: List<ProxyProfile>) {
        list.forEach { profile ->
            if (profile.id in pinging) return@forEach
            scope.launch {
                pinging = pinging + profile.id
                val result = gate.withPermit { PingClient.ping(profile) }
                results = results + (profile.id to result)
                pinging = pinging - profile.id
            }
        }
    }

    LaunchedEffect(settings.autoPingOnList, proxies.size) {
        if (settings.autoPingOnList && proxies.isNotEmpty()) pingProfiles(proxies)
    }

    Scaffold(
        topBar = { HamsafarTopBar(stringResource(R.string.proxies_title), onBack) },
        floatingActionButton = {
            FloatingActionButton(onClick = { onEditProxy(null) }) {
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
                stringResource(R.string.proxies_hint),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(vertical = 8.dp)
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    onClick = { pingProfiles(proxies.filter { it.enabled }) },
                    enabled = proxies.isNotEmpty()
                ) { Text(stringResource(R.string.ping_all)) }
                TextButton(onClick = onOpenRoutes) {
                    Text(stringResource(R.string.routes_title))
                }
            }
            if (proxies.isEmpty()) {
                Text(stringResource(R.string.proxies_empty), modifier = Modifier.padding(top = 24.dp))
            } else {
                LazyColumn {
                    items(proxies, key = { it.id }) { profile ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onEditProxy(profile) }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(profile.name, style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "${profile.type.name} ${profile.host}:${profile.port}",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                PingChip(
                                    result = results[profile.id],
                                    pinging = profile.id in pinging
                                )
                            }
                            TextButton(onClick = { pingProfiles(listOf(profile)) }) {
                                Text(stringResource(R.string.ping_now))
                            }
                            TextButton(
                                onClick = { startSiteTest(profile) },
                                enabled = !testing
                            ) { Text(stringResource(R.string.selftest_button)) }
                            Switch(
                                checked = profile.enabled,
                                onCheckedChange = { enabled ->
                                    scope.launch {
                                        container.proxies.upsert(profile.copy(enabled = enabled))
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
    testProfile?.let { profile ->
        SiteTestDialog(
            title = "Test sites: ${profile.name}",
            text = testText.orEmpty(),
            running = testing,
            onDismiss = {
                if (!testing) {
                    testProfile = null
                    testText = null
                }
            },
            onCopy = { text ->
                clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Hamsafar test sites", text))
            }
        )
    }
}

/** Colored latency chip: gray untested, green/yellow/red by via-proxy median. */
@Composable
internal fun PingChip(result: PingResult?, pinging: Boolean) {
    val dark = isSystemInDarkTheme()
    val gray = if (dark) Color(0xFFBDBDBD) else Color(0xFF9E9E9E)
    val red = if (dark) Color(0xFFEF9A9A) else Color(0xFFD32F2F)
    val green = if (dark) Color(0xFF81C784) else Color(0xFF2E7D32)
    val yellow = if (dark) Color(0xFFFFD54F) else Color(0xFFF9A825)
    val label: String
    val color: Color
    when {
        pinging -> {
            label = "…"
            color = gray
        }
        result == null -> {
            label = stringResource(R.string.ping_never)
            color = gray
        }
        !result.ok -> {
            label = failureLabel(result.failure)
            color = red
        }
        else -> {
            val ms = result.viaProxyMs ?: 0L
            label = stringResource(R.string.ping_result, ms)
            color = when {
                ms <= PingThresholds.GREEN_MS -> green
                ms <= PingThresholds.YELLOW_MS -> yellow
                else -> red
            }
        }
    }
    Box(
        modifier = Modifier
            .padding(top = 4.dp)
            .background(color.copy(alpha = 0.15f), RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        Text(label, color = color, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun failureLabel(failure: PingFailure?): String = when (failure) {
    PingFailure.TIMEOUT -> stringResource(R.string.ping_fail_timeout)
    PingFailure.AUTH_FAILED -> stringResource(R.string.ping_fail_auth)
    PingFailure.REFUSED -> stringResource(R.string.ping_fail_refused)
    PingFailure.UNREACHABLE -> stringResource(R.string.ping_fail_unreachable)
    PingFailure.PROXY_ERROR -> stringResource(R.string.ping_fail_proxy)
    PingFailure.HTTP_ERROR -> stringResource(R.string.ping_fail_http)
    null -> stringResource(R.string.ping_fail_proxy)
}
