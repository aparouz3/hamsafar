package hamsafar.domain

/**
 * Destination matcher for one target spec: IP or CIDR with an optional port
 * or port range.
 *
 * Accepted forms:
 *  - "1.2.3.4", "1.2.3.4:443", "1.2.3.4:8000-8100"
 *  - "10.0.0.0/8", "10.0.0.0/8:443"
 *  - "[2001:db8::1]:443", "2001:db8::/32" (IPv6 needs brackets to carry a port)
 *
 * A bare address is a /32 or /128 via [Cidr], so plain IPs and CIDRs share one
 * code path.
 */
class IpTarget private constructor(val cidr: Cidr, val ports: IntRange?) {

    fun matches(ip: String, port: Int): Boolean =
        cidr.contains(ip) && (ports == null || port in ports)

    /** Canonical form; the UI stores and shows this. */
    override fun toString(): String {
        val base = cidr.toString()
        val bracketed = if (base.contains(':')) "[$base]" else base
        val p = ports ?: return bracketed
        return "$bracketed:${PortSpec.format(p)}"
    }

    companion object {
        /** Returns null when the spec is malformed. */
        fun parse(raw: String): IpTarget? {
            val s = raw.trim()
            if (s.isEmpty()) return null

            var host: String
            var portPart: String? = null

            if (s.startsWith("[")) {
                val close = s.indexOf(']')
                if (close <= 1) return null
                host = s.substring(1, close)
                val rest = s.substring(close + 1)
                if (rest.isNotEmpty()) {
                    if (!rest.startsWith(":")) return null
                    portPart = rest.substring(1)
                }
            } else if (s.count { it == ':' } == 1) {
                // IPv4 (or IPv4 CIDR) with a port. A single colon can never be
                // part of an IPv6 literal, so this split is unambiguous.
                val idx = s.indexOf(':')
                host = s.substring(0, idx)
                portPart = s.substring(idx + 1)
            } else {
                host = s
            }

            val cidr = Cidr.parse(host) ?: return null
            val ports = portPart?.let { PortSpec.parseRange(it) ?: return null }
            return IpTarget(cidr, ports)
        }

        fun normalize(raw: String): String? = parse(raw)?.toString()
    }
}

/** Port / port-range parsing shared by targets and rule entries. */
object PortSpec {

    fun parseRange(raw: String): IntRange? {
        val s = raw.trim()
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
        return range
    }

    fun format(range: IntRange): String =
        if (range.first == range.last) range.first.toString()
        else "${range.first}-${range.last}"
}
