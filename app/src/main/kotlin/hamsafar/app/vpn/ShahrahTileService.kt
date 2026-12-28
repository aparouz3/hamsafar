package hamsafar.app.vpn

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import hamsafar.app.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Quick Settings tile ("از بالای صفحه") so the user can see VPN state and
 * disconnect or reconnect Shahrah directly from the shade without opening
 * the app.
 */
class ShahrahTileService : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watchJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        syncTile(VpnStatus.snapshot.value.state)
        watchJob?.cancel()
        watchJob = scope.launch {
            VpnStatus.snapshot.collect { snap ->
                syncTile(snap.state)
            }
        }
    }

    override fun onStopListening() {
        watchJob?.cancel()
        watchJob = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val state = VpnStatus.snapshot.value.state
        when (state) {
            VpnStatus.State.RUNNING, VpnStatus.State.STARTING -> {
                startService(HamsafarVpnService.stopIntent(this))
            }

            VpnStatus.State.IDLE, VpnStatus.State.STOPPING, VpnStatus.State.ERROR -> {
                if (VpnService.prepare(this) == null) {
                    val intent = HamsafarVpnService.startIntent(this)
                    startForegroundService(intent)
                } else {
                    val launch = Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        val pi = PendingIntent.getActivity(
                            this, 0, launch,
                            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                        )
                        startActivityAndCollapse(pi)
                    } else {
                        // Pre-14: launching the activity collapses the shade on its own.
                        startActivity(launch)
                    }
                }
            }
        }
    }

    private fun syncTile(state: VpnStatus.State) {
        val tile = qsTile ?: return
        tile.state = when (state) {
            VpnStatus.State.RUNNING, VpnStatus.State.STARTING -> Tile.STATE_ACTIVE
            VpnStatus.State.IDLE, VpnStatus.State.STOPPING, VpnStatus.State.ERROR -> Tile.STATE_INACTIVE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when (state) {
                VpnStatus.State.RUNNING -> getString(hamsafar.app.R.string.vpn_state_running)
                VpnStatus.State.STARTING -> getString(hamsafar.app.R.string.vpn_state_starting)
                VpnStatus.State.STOPPING -> getString(hamsafar.app.R.string.vpn_state_stopping)
                VpnStatus.State.IDLE, VpnStatus.State.ERROR -> getString(hamsafar.app.R.string.vpn_state_idle)
            }
        }
        tile.updateTile()
    }

    companion object {
        fun requestSync(context: Context) {
            runCatching {
                requestListeningState(
                    context,
                    ComponentName(context, ShahrahTileService::class.java)
                )
            }
        }
    }
}
