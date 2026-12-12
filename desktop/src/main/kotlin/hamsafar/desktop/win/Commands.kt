package hamsafar.desktop.win

import java.io.File
import java.util.concurrent.TimeUnit

/** Result of one external command. */
data class CmdResult(val exit: Int, val out: String) {
    val ok: Boolean get() = exit == 0
}

/**
 * Runs a native helper. Every Windows change goes through this interface so
 * the journal/recovery logic is unit-testable on Linux with a fake.
 */
interface CommandRunner {
    fun run(exe: String, args: List<String>, timeoutSec: Long = 30): CmdResult
}

/** Spawns the process directly (no shell, no string quoting bugs). */
class ProcessRunner : CommandRunner {
    override fun run(exe: String, args: List<String>, timeoutSec: Long): CmdResult {
        return try {
            val pb = ProcessBuilder(listOf(exe) + args)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val text = proc.inputStream.bufferedReader().use { it.readText() }
            if (!proc.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                CmdResult(-1, text + "\n[timeout after ${timeoutSec}s]")
            } else {
                CmdResult(proc.exitValue(), text)
            }
        } catch (e: Exception) {
            CmdResult(-2, "spawn failed: ${e.message}")
        }
    }

    companion object {
        /** Absolute path to a Windows system tool, so PATH hijacking cannot apply. */
        fun systemExe(name: String): String {
            val root = System.getenv("SystemRoot") ?: "C:\\Windows"
            val candidates = listOf(
                "$root\\System32\\$name",
                "$root\\Sysnative\\$name"
            )
            if (!System.getProperty("os.name").orEmpty().contains("win", true)) return name
            return candidates.firstOrNull { File(it).isFile } ?: name
        }
    }
}
