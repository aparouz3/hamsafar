package hamsafar.domain

/**
 * Destination-port condition: a set of ports and inclusive ranges.
 *
 * Spec forms (each element of the list):
 *  - "443"        single port
 *  - "8000-8100"  inclusive range
 *
 * Invalid specs make [parse] return null; callers surface that via the entry validator.
 */
class PortSet private constructor(private val ranges: List<IntRange>) {

    fun contains(port: Int): Boolean = ranges.any { port in it }

    override fun toString(): String = ranges.joinToString(",") { r ->
        if (r.first == r.last) r.first.toString() else "${r.first}-${r.last}"
    }

    companion object {
        fun parse(specs: List<String>): PortSet? {
            if (specs.isEmpty()) return null
            val ranges = ArrayList<IntRange>(specs.size)
            for (spec in specs) {
                val s = spec.trim()
                if (s.isEmpty()) return null
                val dash = s.indexOf('-')
                val range = if (dash >= 0) {
                    val lo = s.substring(0, dash).trim().toIntOrNull() ?: return null
                    val hi = s.substring(dash + 1).trim().toIntOrNull() ?: return null
                    if (lo > hi) return null
                    lo..hi
                } else {
                    val p = s.toIntOrNull() ?: return null
                    p..p
                }
                if (range.first !in 1..65535 || range.last !in 1..65535) return null
                ranges += range
            }
            return PortSet(ranges)
        }

        fun of(vararg ports: Int): PortSet = PortSet(ports.map { it..it })
    }
}
