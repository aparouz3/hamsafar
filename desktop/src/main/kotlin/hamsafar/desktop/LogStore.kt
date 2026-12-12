package hamsafar.desktop

import hamsafar.desktop.win.WindowsPaths
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Log sink for the desktop app: one file per UTC day under
 * `%LOCALAPPDATA%\Shahrah\logs\`, size-capped across the whole directory
 * (oldest deleted first), plus an in-memory ring for the live Logs screen.
 * Line format matches the Android `TunnelLog` so device reports are
 * comparable (`HH:mm:ss message`).
 */
class LogStore(
    private val dir: File = WindowsPaths.logsDir(),
    private val capBytes: Long = 4L * 1024 * 1024,
    private val ringCapacity: Int = 2000
) {
    private val stamp = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val ring = CopyOnWriteArrayList<String>()
    private val dateStamp = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    @Volatile private var file: File? = null
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    @Synchronized
    private fun currentFile(): File {
        val today = dateStamp.format(Date())
        val existing = file
        if (existing != null && existing.name.startsWith(today)) return existing
        dir.mkdirs()
        val next = File(dir, "shahrah-$today.log")
        file = next
        return next
    }

    fun addListener(l: (String) -> Unit) { listeners.add(l) }
    fun removeListener(l: (String) -> Unit) { listeners.remove(l) }

    fun log(message: String) {
        val line = stamp.format(Date()) + " " + message
        ring.add(line)
        while (ring.size > ringCapacity) ring.removeAt(0)
        listeners.forEach { runCatching { it(line) } }
        runCatching {
            val f = currentFile()
            f.appendText(line + "\n", Charsets.UTF_8)
            trimIfNeeded()
        }
    }

    private fun trimIfNeeded() {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".log") }?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (old in files) {
            if (total <= capBytes || files.size <= 1) break
            total -= old.length()
            old.delete()
        }
    }

    fun recent(max: Int = ringCapacity): List<String> = ring.takeLast(max)

    fun logFiles(): List<File> = dir.listFiles { f -> f.isFile && f.name.endsWith(".log") }?.toList() ?: emptyList()
}
