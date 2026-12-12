package hamsafar.desktop.win

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import java.io.File

/**
 * UAC handling. Checks and re-launches only; no manifest edits — the
 * jpackage launcher stays `asInvoker` so the normal path needs no prompt.
 *
 * Checked against Microsoft Learn:
 *  - `IsUserAnAdmin` (shellapi.h; deprecated by MS but still the documented,
 *    non-zero-means-admin check used industry-wide).
 *  - `ShellExecuteW` with the `runas` verb raises the UAC prompt; return value
 *    is an HINSTANCE whose numeric value > 32 means success (<= 32 is an
 *    error code, per the docs).
 */
object Elevation {

    private interface Shell32Lib : Library {
        fun IsUserAnAdmin(): Int
        fun ShellExecuteW(hwnd: Pointer?, operation: WString?, file: WString?, parameters: WString?, directory: WString?, show: Int): Pointer?
    }

    private val shell32: Shell32Lib? by lazy {
        if (!NativeLibs.isWindows) null else runCatching { Native.load("shell32", Shell32Lib::class.java) }.getOrNull()
    }

    fun isAdmin(): Boolean = try {
        (shell32?.IsUserAnAdmin() ?: 0) != 0
    } catch (_: Throwable) {
        false
    }

    /** Path of the running launcher: Shahrah.exe under jpackage, or the java binary in a dev run. */
    fun selfExecutable(): File =
        File(ProcessHandle.current().info().command().orElse(""))

    /**
     * Raises UAC for [args]. Returns true when the elevated process was
     * started; the caller must quit this instance (two instances would race
     * for the adapter).
     */
    fun relaunchElevated(args: List<String>): Boolean {
        val sh = shell32 ?: return false
        val exe = selfExecutable()
        if (!exe.isFile) return false
        val (target, params) = if (exe.name.lowercase().endsWith(".exe")) {
            exe.absolutePath to args.joinToString(" ")
        } else {
            val cp = System.getProperty("java.class.path").orEmpty()
            exe.absolutePath to (listOf("-cp", "\"$cp\"", "hamsafar.desktop.MainKt") + args).joinToString(" ")
        }
        return try {
            val r = sh.ShellExecuteW(
                null,
                WString("runas"),
                WString(target),
                WString(params),
                WString(exe.parentFile?.absolutePath ?: ""),
                1 // SW_SHOWNORMAL
            )
            r != null && Pointer.nativeValue(r) > 32
        } catch (_: Throwable) {
            false
        }
    }
}
