package hamsafar.app.ui

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import hamsafar.app.vpn.TunnelLog
import java.util.concurrent.atomic.AtomicLong

/**
 * v0.7.15 main-thread watchdog.
 *
 * The v0.7.14 device log showed no `ui-stall` lines because nothing ever
 * measured the UI thread — the freeze had to be inferred. This watchdog
 * posts a token to the main handler every [TICK_MS] and waits [STALL_MS]
 * for it to be acknowledged; if it is not, it logs `ui-stall` with the
 * current screen and the top of the main thread stack, so the next
 * freeze is self-describing. `screenOpened` logs `screen-open name=…
 * ms=…` when a screen reaches its first frame.
 *
 * Cost: one daemon thread sleeping ~[TICK_MS]+[STALL_MS] per token and one
 * posted runnable per token. No IO, no allocation beyond the log line on a
 * stall.
 */
object UiWatchdog {

    private const val TICK_MS = 250L
    private const val STALL_MS = 500L

    private val handler = Handler(Looper.getMainLooper())
    private val acked = AtomicLong(0)

    @Volatile
    private var started = false

    @Volatile
    private var screen = "home"

    /** Start once (from HamsafarApp.onCreate). Subsequent calls are no-ops. */
    fun start() {
        synchronized(this) {
            if (started) return
            started = true
        }
        Thread {
            var seq = 0L
            while (true) {
                try {
                    Thread.sleep(TICK_MS)
                } catch (_: InterruptedException) {
                    continue
                }
                val n = ++seq
                val sent = SystemClock.uptimeMillis()
                handler.post { acked.set(n) }
                try {
                    Thread.sleep(STALL_MS)
                } catch (_: InterruptedException) {
                    continue
                }
                if (acked.get() != n) {
                    // Main thread did not consume the token within the
                    // window: log once per missed token, with the stack of
                    // whatever it is stuck in.
                    val stack = Looper.getMainLooper().thread.stackTrace
                        .drop(1)
                        .take(8)
                        .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                    val ms = SystemClock.uptimeMillis() - sent
                    TunnelLog.add("ui-stall ms=$ms screen=$screen stack=$stack")
                }
            }
        }.apply {
            name = "ui-watchdog"
            isDaemon = true
            start()
        }
    }

    /** Current visible screen name, e.g. home/routes/route/globals. */
    fun setScreen(name: String) {
        screen = name
    }

    /**
     * Called after a screen's first frame is drawn. `sinceMs` is the
     * uptime when navigation started; `ms` is the time to first frame.
     */
    fun screenOpened(name: String, sinceMs: Long) {
        screen = name
        TunnelLog.add("screen-open name=$name ms=${SystemClock.uptimeMillis() - sinceMs}")
    }
}
