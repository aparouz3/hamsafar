package hamsafar.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import hamsafar.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Full-screen picker over every installed app.
 *
 * The previous implementation used `queryIntentActivities(MAIN/LAUNCHER)`
 * without QUERY_ALL_PACKAGES, so Android 11+ package visibility returned mostly
 * system packages — on a Samsung phone that looked like "only Samsung apps".
 * This picker uses `getInstalledApplications()` and the manifest now declares
 * QUERY_ALL_PACKAGES (plus the MIUI runtime permission, requested on the
 * permissions screen).
 */
@Composable
fun AppPickerDialog(
    initialSelected: Set<String>,
    onDismiss: () -> Unit,
    onConfirm: (Set<String>) -> Unit
) {
    val context = LocalContext.current
    var search by remember { mutableStateOf("") }
    var includeSystem by remember { mutableStateOf(false) }
    var apps by remember { mutableStateOf<List<AppEntry>?>(null) }
    var diag by remember { mutableStateOf<AppListDiagnostics?>(null) }
    var selected by remember { mutableStateOf(initialSelected) }
    var manual by remember { mutableStateOf("") }
    var manualError by remember { mutableStateOf(false) }

    LaunchedEffect(includeSystem) {
        apps = null
        apps = loadInstalledApps(context, includeSystem)
        diag = withContext(Dispatchers.IO) { appListDiagnostics(context) }
    }

    val list = remember(apps, search, selected) {
        val all = apps.orEmpty()
        val q = search.trim().lowercase()
        val filtered = if (q.isEmpty()) all else all.filter {
            it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
        }
        filtered.sortedWith(
            compareBy({ it.packageName !in selected }, { it.label.lowercase() })
        )
    }

    val errPackage = stringResource(R.string.error_package_invalid)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(R.string.app_picker_title),
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.action_cancel))
                    }
                }
                Text(
                    stringResource(R.string.app_picker_selected_count, selected.size),
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    label = { Text(stringResource(R.string.app_picker_search)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.app_picker_show_system),
                        modifier = Modifier.weight(1f)
                    )
                    Switch(checked = includeSystem, onCheckedChange = { includeSystem = it })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = manual,
                        onValueChange = { manual = it; manualError = false },
                        label = { Text(stringResource(R.string.app_picker_manual)) },
                        singleLine = true,
                        isError = manualError,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    IconButton(onClick = {
                        val pkg = manual.trim()
                        if (isValidPackageName(pkg)) {
                            selected = selected + pkg
                            manual = ""
                        } else {
                            manualError = true
                        }
                    }) {
                        Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.app_picker_add))
                    }
                }
                if (manualError) {
                    Text(errPackage, color = MaterialTheme.colorScheme.error)
                }

                val d = diag
                if (d != null && d.suspicious) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.app_picker_help_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                Spacer(Modifier.height(4.dp))
                val shown = apps
                if (shown == null) {
                    Text(stringResource(R.string.apps_loading), modifier = Modifier.padding(top = 16.dp))
                } else {
                    Text(
                        stringResource(
                            R.string.app_picker_count,
                            shown.size,
                            d?.system ?: 0,
                            d?.user ?: 0
                        ),
                        style = MaterialTheme.typography.bodySmall
                    )
                    LazyColumn(modifier = Modifier.weight(1f)) {
                        items(list, key = { it.packageName }) { app ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        selected = if (app.packageName in selected)
                                            selected - app.packageName
                                        else selected + app.packageName
                                    }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = app.packageName in selected,
                                    onCheckedChange = { checked ->
                                        selected = if (checked) selected + app.packageName
                                        else selected - app.packageName
                                    }
                                )
                                val icon = app.icon
                                if (icon != null) {
                                    Image(
                                        bitmap = icon,
                                        contentDescription = null,
                                        modifier = Modifier
                                            .size(36.dp)
                                            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
                                    )
                                } else {
                                    Spacer(Modifier.size(36.dp))
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(app.label)
                                    Text(
                                        app.packageName + if (app.isSystem) " · system" else "",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { onConfirm(selected) }) { Text(stringResource(R.string.action_done)) }
                }
            }
        }
    }
}

internal fun isValidPackageName(pkg: String): Boolean {
    if (pkg.length !in 3..255 || !pkg.contains('.')) return false
    return pkg.split('.').all { part ->
        part.isNotEmpty() &&
            part.first().isLetter() &&
            part.all { it.isLetterOrDigit() || it == '_' }
    }
}
