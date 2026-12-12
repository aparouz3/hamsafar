package hamsafar.desktop.win

import com.sun.jna.Native
import java.io.File

/**
 * Per-user WinINet proxy state. Values live in the documented registry key
 * `HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings`
 * (ProxyEnable, ProxyServer, ProxyOverride, AutoConfigURL). Changes are
 * followed by `InternetSetOptionW(NULL, INTERNET_OPTION_SETTINGS_CHANGED)`
 * and `..._REFRESH` so running apps notice, per Microsoft's own guidance.
 *
 * Every write is journaled by the caller BEFORE it happens; this class only
 * reads/writes the four values.
 */
data class WinProxyState(
    val enable: Boolean,
    val server: String,
    val override: String,
    val autoConfig: String
) {
    companion object {
        val EMPTY = WinProxyState(false, "", "", "")

        /** Hosts that must bypass the loopback proxy; keeps local dev working. */
        const val DEFAULT_OVERRIDE = "localhost;127.*;10.*;172.16.*-172.31.*;192.168.*;<local>"
    }
}

class SystemProxy(private val runner: CommandRunner = ProcessRunner()) {

    private val reg get() = ProcessRunner.systemExe("reg.exe")
    private val key = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings"

    fun read(): WinProxyState {
        val out = runner.run(reg, listOf("query", key)).out
        val map = parseRegQuery(out)
        return WinProxyState(
            enable = (map["ProxyEnable"]?.trim() ?: "0") != "0",
            server = map["ProxyServer"] ?: "",
            override = map["ProxyOverride"] ?: "",
            autoConfig = map["AutoConfigURL"] ?: ""
        )
    }

    fun write(state: WinProxyState) {
        setString("ProxyEnable", if (state.enable) "1" else "0", dword = true)
        if (state.server.isBlank()) delete("ProxyServer") else setString("ProxyServer", state.server)
        if (state.override.isBlank()) delete("ProxyOverride") else setString("ProxyOverride", state.override)
        if (state.autoConfig.isBlank()) delete("AutoConfigURL") else setString("AutoConfigURL", state.autoConfig)
        notifyWinInet()
    }

    private fun setString(name: String, value: String, dword: Boolean = false) {
        val args = mutableListOf("add", key, "/v", name, "/t", if (dword) "REG_DWORD" else "REG_SZ", "/d", value, "/f")
        runner.run(reg, args)
    }

    private fun delete(name: String) {
        runner.run(reg, listOf("delete", key, "/v", name, "/f"))
    }

    /** Broadcasts the settings change; failure is logged, not fatal. */
    fun notifyWinInet(): Boolean {
        if (!NativeLibs.isWindows) return false
        return runCatching {
            val lib = Native.load(NativeLibs.WININET, WininetLib::class.java)
            val changed = lib.InternetSetOptionW(null, INTERNET_OPTION_SETTINGS_CHANGED, null, 0)
            val refreshed = lib.InternetSetOptionW(null, INTERNET_OPTION_REFRESH, null, 0)
            changed != 0 && refreshed != 0
        }.getOrDefault(false)
    }

    companion object {
        const val INTERNET_OPTION_REFRESH = 37
        const val INTERNET_OPTION_SETTINGS_CHANGED = 39

        /**
         * `reg query` output lines look like:
         *   `    ProxyEnable    REG_DWORD    0x1`
         * or `    ProxyServer    REG_SZ    127.0.0.1:10800`.
         */
        fun parseRegQuery(text: String): Map<String, String> {
            val map = HashMap<String, String>()
            for (line in text.lines()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || !trimmed.contains("REG_")) continue
                val parts = trimmed.split(Regex("\\s{2,}"))
                if (parts.size < 3) continue
                val name = parts[0]
                var value = parts[2]
                if (parts[1] == "REG_DWORD") {
                    value = value.removePrefix("0x").toIntOrNull(16)?.toString() ?: value
                }
                map[name] = value
            }
            return map
        }
    }
}

/** Relaunching the app elevated (ShellExecuteW "runas") for TUN mode. */
object Elevation {

    fun isAdmin(): Boolean {
        if (!NativeLibs.isWindows) return false
        return runCatching {
            val lib = Native.load("shell32", Shell32Lib::class.java)
            lib.IsUserAnAdmin() != 0
        }.getOrDefault(false)
    }

    /**
     * Relaunches the current image elevated, forwarding the arguments. Returns
     * false when the user cancels the UAC prompt (ShellExecute returns <= 32).
     * The caller quits after a successful relaunch.
     */
    fun relaunchElevated(extraArgs: List<String>): Boolean {
        if (!NativeLibs.isWindows) return false
        val exe = ProcessHandle.current().info().command().orElse(null) ?: return false
        val args = extraArgs.joinToString(" ")
        return runCatching {
            val lib = Native.load("shell32", Shell32Lib::class.java)
            val result = lib.ShellExecuteW(
                null,
                com.sun.jna.WString("runas"),
                com.sun.jna.WString(exe),
                com.sun.jna.WString(args),
                com.sun.jna.WString(File(exe).parent ?: ""),
                1
            )
            result != null && com.sun.jna.Pointer.nativeValue(result) > 32
        }.getOrDefault(false)
    }
}
