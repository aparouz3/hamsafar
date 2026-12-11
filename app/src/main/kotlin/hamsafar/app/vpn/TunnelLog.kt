package hamsafar.app.vpn

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Small in-memory log of what the tunnel did (dial decisions, DNS answers,
 * dial failures). Kept in the process so the Settings screen can hand a
 * shareable dump to the user — without a device logcat there is no way to
 * diagnose "nothing connects" reports.
 */
object TunnelLog {

    private const val CAPACITY = 800

    private val lines = ArrayDeque<String>()
    private val stamp = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun add(message: String) {
        val line = stamp.format(Date()) + " " + message
        synchronized(lines) {
            if (lines.size >= CAPACITY) lines.removeFirst()
            lines.addLast(line)
        }
    }

    fun dump(): String = synchronized(lines) { lines.joinToString("\n") }

    fun clear() = synchronized(lines) { lines.clear() }
}
