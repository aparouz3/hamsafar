package hamsafar.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.core.content.ContextCompat
import hamsafar.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One-stop permission check. Nothing here blocks the app: every row is
 * optional and degrades to the manual package-name entry in the picker.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PermissionsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var diag by remember { mutableStateOf<AppListDiagnostics?>(null) }
    var vpnPrepared by remember { mutableStateOf(VpnService.prepare(context) == null) }
    var notificationsGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val powerManager = remember { context.getSystemService(PowerManager::class.java) }
    var batteryExempt by remember {
        mutableStateOf(
            powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: true
        )
    }
    val oemPermission = remember { oemInstalledAppsPermission(context) }
    var oemGranted by remember {
        mutableStateOf(
            oemPermission == null ||
                ContextCompat.checkSelfPermission(context, oemPermission) == PackageManager.PERMISSION_GRANTED
        )
    }

    suspend fun refresh() {
        diag = appListDiagnostics(context)
        vpnPrepared = VpnService.prepare(context) == null
        notificationsGranted =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        batteryExempt = powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: true
        oemGranted = oemPermission == null ||
            ContextCompat.checkSelfPermission(context, oemPermission) == PackageManager.PERMISSION_GRANTED
    }

    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { refresh() } }

    val vpnLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { refresh() }
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refresh() }
    val oemLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refresh() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.permissions_title)) },
                navigationIcon = {
                    TextButton(onClick = onBack) { Text(stringResource(R.string.action_back)) }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            Text(stringResource(R.string.permissions_intro), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(12.dp))

            // 1. VPN consent
            PermissionRow(
                title = stringResource(R.string.permissions_vpn),
                granted = vpnPrepared,
                description = stringResource(R.string.permissions_vpn_desc),
                action = {
                    if (!vpnPrepared) {
                        Button(onClick = {
                            VpnService.prepare(context)?.let { vpnLauncher.launch(it) }
                        }) { Text(stringResource(R.string.permissions_grant)) }
                    }
                }
            )

            // 2. notifications
            PermissionRow(
                title = stringResource(R.string.permissions_notifications),
                granted = notificationsGranted,
                description = stringResource(R.string.permissions_notifications_desc),
                action = {
                    if (!notificationsGranted) {
                        Button(onClick = { notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                            Text(stringResource(R.string.permissions_grant))
                        }
                    }
                }
            )

            // 3. full app list
            val d = diag
            PermissionRow(
                title = stringResource(R.string.permissions_applist),
                granted = d != null && !d.suspicious,
                description = if (d == null) stringResource(R.string.apps_loading) else
                    stringResource(
                        R.string.permissions_applist_desc,
                        d.total,
                        d.system,
                        d.user,
                        d.launcher
                    ),
                action = {
                    Column {
                        if (oemPermission != null && !oemGranted) {
                            Button(onClick = { oemLauncher.launch(oemPermission) }) {
                                Text(stringResource(R.string.permissions_grant))
                            }
                            Spacer(Modifier.height(4.dp))
                        }
                        OutlinedButton(onClick = {
                            val intent = Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null)
                            )
                            context.startActivity(intent)
                        }) {
                            Text(stringResource(R.string.permissions_open_settings))
                        }
                    }
                }
            )
            if (diag?.suspicious == true) {
                Text(
                    stringResource(R.string.permissions_applist_steps),
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(8.dp))
            }

            // 4. battery optimisation (optional)
            PermissionRow(
                title = stringResource(R.string.permissions_battery),
                granted = batteryExempt,
                description = stringResource(R.string.permissions_battery_desc),
                action = {
                    OutlinedButton(onClick = {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                        }
                    }) { Text(stringResource(R.string.permissions_open_settings)) }
                }
            )

            Spacer(Modifier.height(12.dp))

            TextButton(
                onClick = { scope.launch { withContext(Dispatchers.IO) { refresh() } } },
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(R.string.permissions_recheck)) }
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    granted: Boolean,
    description: String,
    action: @Composable () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
        verticalAlignment = Alignment.Top
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                (if (granted) "✓ " else "• ") + title,
                style = MaterialTheme.typography.titleMedium,
                color = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
            )
            Text(description, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.width(8.dp))
        action()
    }
    HorizontalDivider()
}
