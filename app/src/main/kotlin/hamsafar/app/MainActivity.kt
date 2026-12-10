package hamsafar.app

import android.Manifest
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import hamsafar.app.vpn.HamsafarVpnService
import hamsafar.app.vpn.VpnStatus

class MainActivity : ComponentActivity() {

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            startVpnService()
        } else {
            Toast.makeText(this, R.string.vpn_permission_denied, Toast.LENGTH_SHORT).show()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* granted or denied: the foreground notification still shows in the shade */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()
        setContent {
            val status by VpnStatus.snapshot.collectAsState()
            HamsafarScreen(
                status = status,
                onToggle = { toggle() }
            )
        }
    }

    private fun toggle() {
        when (VpnStatus.snapshot.value.state) {
            VpnStatus.State.RUNNING, VpnStatus.State.STARTING -> stopVpnService()
            VpnStatus.State.STOPPING -> Unit
            VpnStatus.State.IDLE, VpnStatus.State.ERROR -> prepareAndStart()
        }
    }

    private fun prepareAndStart() {
        val intent = VpnService.prepare(this)
        if (intent != null) {
            vpnPermissionLauncher.launch(intent)
        } else {
            startVpnService()
        }
    }

    private fun startVpnService() {
        startService(HamsafarVpnService.startIntent(this))
    }

    private fun stopVpnService() {
        startService(HamsafarVpnService.stopIntent(this))
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@Composable
fun HamsafarScreen(status: VpnStatus.Snapshot, onToggle: () -> Unit) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = stringResource(R.string.app_name),
                    fontSize = 48.sp,
                    fontWeight = FontWeight.Bold
                )
                val stateText = when (status.state) {
                    VpnStatus.State.IDLE -> stringResource(R.string.vpn_state_idle)
                    VpnStatus.State.STARTING -> stringResource(R.string.vpn_state_starting)
                    VpnStatus.State.RUNNING -> stringResource(R.string.vpn_state_running)
                    VpnStatus.State.STOPPING -> stringResource(R.string.vpn_state_stopping)
                    VpnStatus.State.ERROR -> stringResource(
                        R.string.vpn_state_error, status.message ?: ""
                    )
                }
                Text(
                    text = stateText,
                    fontSize = 20.sp,
                    modifier = Modifier.padding(top = 12.dp)
                )
                if (status.state == VpnStatus.State.RUNNING) {
                    Text(
                        text = "Active flows: ${status.activeFlows}",
                        fontSize = 14.sp,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
                val isRunning = status.state == VpnStatus.State.RUNNING ||
                    status.state == VpnStatus.State.STARTING
                Button(
                    onClick = onToggle,
                    enabled = status.state != VpnStatus.State.STOPPING,
                    modifier = Modifier
                        .padding(top = 32.dp)
                        .width(200.dp)
                        .height(56.dp)
                ) {
                    Text(
                        text = stringResource(
                            if (isRunning) R.string.vpn_disconnect else R.string.vpn_connect
                        )
                    )
                }
            }
        }
    }
}
