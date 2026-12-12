package hamsafar.domain

/**
 * Network-prefix matcher for IPv4 and IPv6 literals.
 *
 * Pure JVM bit math on parsed byte arrays; no InetAddress (which would
 * attempt DNS resolution for hostnames and pull in resolver state).
 *
 * Accepted spec forms:
 *  - "10.0.0.0/8", "192.168.0.0/16", "203.0.113.7/32"
 *  - "203.0.113.7"          (bare IPv4 -> /32)
 *  - "2001:db8::/32", "::1" (bare IPv6 -> /128)
 */
class Cidr private constructor(
    private val bytes: ByteArray,
    val prefixBits: Int
) {
    private val byteLen: Int get() = bytes.size

    fun contains(ip: String): Boolean {
        val candidate = parseAddress(ip) ?: return false
        if (candidate.size != byteLen) return false
        val fullBytes = prefixBits / 8
        for (i in 0 until fullBytes) {
            if (candidate[i] != bytes[i]) return false
        }
        val remBits = prefixBits % 8
        if (remBits > 0) {
            val mask = (0xFF shl (8 - remBits)) and 0xFF
            val a = candidate[fullBytes].toInt() and 0xFF
            val b = bytes[fullBytes].toInt() and 0xFF
            if ((a and mask) != (b and mask)) return false
        }
        return true
    }

    /** Canonical network address (host bits zero), e.g. "10.0.0.0". */
    fun networkAddress(): String = formatAddress(bytes)

    /** IPv4 base address as unsigned 32-bit network-order int, or -1 for IPv6. */
    fun baseInt(): Int = if (bytes.size == 4) {
        ((bytes[0].toInt() and 0xFF) shl 24) or ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
    } else {
        -1
    }

    /** True when the two prefixes share any address (either contains the other's base). */
    fun overlaps(other: Cidr): Boolean {
        if (bytes.size != other.bytes.size) return false
        return contains(other.networkAddress()) || other.contains(networkAddress())
    }

    override fun toString(): String = "${formatAddress(bytes)}/$prefixBits"

    companion object {
        /** Returns null when the spec is malformed. */
        fun parse(spec: String): Cidr? {
            val trimmed = spec.trim()
            if (trimmed.isEmpty()) return null
            val slash = trimmed.indexOf('/')
            val addrPart: String
            val prefixPart: String?
            if (slash >= 0) {
                addrPart = trimmed.substring(0, slash)
                prefixPart = trimmed.substring(slash + 1)
            } else {
                addrPart = trimmed
                prefixPart = null
            }
            val bytes = parseAddress(addrPart) ?: return null
            val maxBits = bytes.size * 8
            val prefix = when {
                prefixPart == null -> maxBits
                else -> prefixPart.toIntOrNull()?.takeIf { it in 0..maxBits } ?: return null
            }
            // Normalise host bits so equality/toString are canonical.
            val masked = bytes.copyOf()
            val fullBytes = prefix / 8
            val remBits = prefix % 8
            if (remBits > 0) {
                val mask = (0xFF shl (8 - remBits)) and 0xFF
                masked[fullBytes] = (masked[fullBytes].toInt() and mask).toByte()
                for (i in fullBytes + 1 until masked.size) masked[i] = 0
            } else {
                for (i in fullBytes until masked.size) masked[i] = 0
            }
            return Cidr(masked, prefix)
        }

        /** Parses an IPv4 or IPv6 literal into raw bytes; null when malformed. */
        fun parseAddress(ip: String): ByteArray? {
            val t = ip.trim()
            return if (t.contains(':')) parseIpv6(t) else parseIpv4(t)
        }

        private fun parseIpv4(ip: String): ByteArray? {
            val octets = ip.split(".")
            if (octets.size != 4) return null
            val arr = ByteArray(4)
            for (i in 0..3) {
                val v = octets[i].toIntOrNull()
                if (v == null || v !in 0..255) return null
                arr[i] = v.toByte()
            }
            return arr
        }

        private fun parseIpv6(input: String): ByteArray? {
            var ip = input
            // Zone id (fe80::1%wlan0) is not meaningful for prefix match.
            ip = ip.substringBefore('%')
            // Embedded IPv4 tail, e.g. ::ffff:192.168.0.1
            var v4Tail: ByteArray? = null
            val lastColon = ip.lastIndexOf(':')
            if (lastColon >= 0 && ip.indexOf('.', lastColon) >= 0) {
                v4Tail = parseIpv4(ip.substring(lastColon + 1)) ?: return null
                ip = ip.substring(0, lastColon + 1) + "0:0"
                if (ip.endsWith("::0:0")) {
                    // handled by generic path below
                }
            }
            val out = IntArray(8)
            val groups: List<String>
            val doubleColonAt: Int
            if (ip == "::") {
                return ByteArray(16)
            }
            val dc = ip.indexOf("::")
            if (dc >= 0) {
                if (ip.indexOf("::", dc + 1) >= 0) return null
                val left = if (dc == 0) emptyList() else ip.substring(0, dc).split(":")
                val right = if (dc + 2 >= ip.length) emptyList() else ip.substring(dc + 2).split(":")
                if (left.size + right.size > 8) return null
                groups = left + right
                doubleColonAt = left.size
            } else {
                groups = ip.split(":")
                if (groups.size != 8) return null
                doubleColonAt = -1
            }
            val parsed = groups.map { g ->
                if (g.isEmpty()) 0
                else g.toIntOrNull(16)?.takeIf { it in 0..0xFFFF } ?: return null
            }
            if (doubleColonAt < 0) {
                for (i in 0..7) out[i] = parsed[i]
            } else {
                val suffixLen = parsed.size - doubleColonAt
                for (i in 0 until doubleColonAt) out[i] = parsed[i]
                for (i in 0 until suffixLen) out[8 - suffixLen + i] = parsed[doubleColonAt + i]
            }
            val bytes = ByteArray(16)
            for (i in 0..7) {
                bytes[i * 2] = (out[i] shr 8).toByte()
                bytes[i * 2 + 1] = out[i].toByte()
            }
            if (v4Tail != null) {
                bytes[12] = v4Tail[0]; bytes[13] = v4Tail[1]
                bytes[14] = v4Tail[2]; bytes[15] = v4Tail[3]
            }
            return bytes
        }

        internal fun formatAddress(bytes: ByteArray): String =
            if (bytes.size == 4) {
                bytes.joinToString(".") { (it.toInt() and 0xFF).toString() }
            } else {
                val groups = (0 until 8).map { i ->
                    ((bytes[i * 2].toInt() and 0xFF) shl 8) or (bytes[i * 2 + 1].toInt() and 0xFF)
                }
                compressIpv6(groups)
            }

        private fun compressIpv6(groups: List<Int>): String {
            // Find longest run of zeros for :: compression.
            var bestStart = -1
            var bestLen = 0
            var i = 0
            while (i < 8) {
                if (groups[i] == 0) {
                    var j = i
                    while (j < 8 && groups[j] == 0) j++
                    if (j - i > bestLen) { bestLen = j - i; bestStart = i }
                    i = j
                } else i++
            }
            if (bestLen < 2) bestStart = -1
            val hex = groups.map { Integer.toHexString(it) }
            return if (bestStart < 0) {
                hex.joinToString(":")
            } else {
                val head = hex.subList(0, bestStart).joinToString(":")
                val tail = hex.subList(bestStart + bestLen, 8).joinToString(":")
                "$head::$tail"
            }
        }
    }
}
