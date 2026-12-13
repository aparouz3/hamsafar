package hamsafar.desktop

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import hamsafar.desktop.win.TunnelRuntime
import hamsafar.desktop.WindowsPaths
import java.io.File
import javax.swing.JOptionPane

/**
 * Entry point. Modes:
 *   (none)        GUI; `--autoconnect` means the elevated relaunch should connect.
 *   --selftest    prints PASS/FAIL lines and exits 0/1 (never touches routes).
 *   --repair      runs journal recovery + blunt cleanup, prints one line, exits.
 */
fun main(args: Array<String>) {
    val store = DesktopStore(WindowsPaths.appDataDir())
    val logs = LogStore()
    if (args.contains("--selftest")) {
        val test = SelfTest(store)
        val checks = test.run()
        print(test.render(checks))
        kotlin.system.exitProcess(if (checks.all { it.pass }) 0 else 1)
    }
    if (args.contains("--probe-socket")) {
        println(hamsafar.desktop.win.SocketProbe.run())
        kotlin.system.exitProcess(0)
    }
    if (args.contains("--smoke-tun")) {
        // CI only: proves whether the runner permits a real Wintun adapter.
        // No routes, no DNS, no address — create, open a session, wait for one
        // packet for a second, close. Exit 0 means the data plane can start.
        val ok = runCatching { hamsafar.desktop.win.WintunSmoke.run() }
            .getOrElse { e -> "FAIL wintun-smoke ${e.javaClass.simpleName}: ${e.message}" }
        println(ok)
        kotlin.system.exitProcess(if (ok.startsWith("PASS")) 0 else 1)
    }
    if (args.contains("--repair")) {
        val runtime = TunnelRuntime(store, logs::log)
        println(runtime.repair())
        kotlin.system.exitProcess(0)
    }
    val runtime = TunnelRuntime(store, logs::log)
    if (args.contains("--autoconnect")) {
        // Elevated instance: connect before the window is usable so a failed
        // elevation path is visible as an error line, not a silent no-op.
        runCatching { runtime.connectTun() }
    }
    val state = UiState(store, logs, runtime)
    Thread.setDefaultUncaughtExceptionHandler { _, e ->
        logs.log("ui-crash ${e.javaClass.simpleName}: ${e.message}")
    }
    application {
        Window(
            onCloseRequest = {
                runCatching { runtime.disconnect() }
                exitApplication()
            },
            title = "Shahrah",
            state = rememberWindowState(size = DpSize(980.dp, 680.dp))
        ) {
            AppUi(state)
        }
    }
}

/** Keeps the JVM message for a startup failure visible instead of a silent exit. */
internal fun fatal(message: String) {
    JOptionPane.showMessageDialog(null, message, "Shahrah", JOptionPane.ERROR_MESSAGE)
}
