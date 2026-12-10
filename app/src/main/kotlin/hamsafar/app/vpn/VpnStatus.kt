package hamsafar.app.vpn

import android.content.Context
import hamsafar.domain.FakeDns
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Live, in-memory status of the VPN service, shared by the service (writer)
 * and the UI (reader). One process, so a plain [StateFlow] is enough —
 * no IPC, no ContentProvider, no persisted state.
 */
object VpnStatus {

    enum class State { IDLE, STARTING, RUNNING, STOPPING, ERROR }

    data class Snapshot(
        val state: State = State.IDLE,
        val message: String? = null,
        val activeFlows: Int = 0,
        val startedAtMs: Long = 0L
    )

    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    fun set(state: State, message: String? = null) {
        _snapshot.value = _snapshot.value.copy(state = state, message = message)
    }

    fun setFlows(count: Int) {
        _snapshot.value = _snapshot.value.copy(activeFlows = count)
    }

    fun markStarted() {
        _snapshot.value = Snapshot(
            state = State.RUNNING,
            message = null,
            activeFlows = _snapshot.value.activeFlows,
            startedAtMs = System.currentTimeMillis()
        )
    }

    fun reset() {
        _snapshot.value = Snapshot(activeFlows = 0)
    }
}

/**
 * Process-wide fake-DNS allocator. One instance for the whole process so
 * the TUN read loop (allocates) and the dial path (reverse-looks-up) see
 * the same mapping. Holds no Android references.
 */
object FakeDnsHolder {
    val instance: FakeDns = FakeDns()
    fun clear() = instance.clear()
}

/**
 * Single access point the UI uses to reach the container without
 * depending on `HamsafarApp` directly. `attach` is called from
 * `Application.onCreate`.
 */
internal object ContainerHolder {
    @Volatile
    var container: hamsafar.app.AppContainer? = null
        private set

    fun attach(container: hamsafar.app.AppContainer) {
        this.container = container
    }

    fun from(context: Context): hamsafar.app.AppContainer =
        container ?: (context.applicationContext as hamsafar.app.HamsafarApp).container.also { container = it }
}
