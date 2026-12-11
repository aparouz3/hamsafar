package hamsafar.domain

/**
 * Detection of ISP DNS-poisoning sinkholes.
 *
 * Iranian networks answer blocked domains (youtube, x.com, facebook,
 * whatsapp, googlevideo, ...) with one private address, `10.10.34.36`, that
 * never accepts connections. That address lives inside 10.0.0.0/8, so a
 * naive LAN-bypass rule sends the flow DIRECT and it hangs until the dial
 * timeout. A flow whose destination is a suspect sinkhole must therefore be
 * decided by app + domain only and must never be dialed directly.
 *
 * Two independent checks:
 *  - [isSuspect]: the destination is inside a configured sinkhole range.
 *  - [isPoisonedAnswer]: a *public* domain was answered with a private,
 *    CGNAT, loopback or otherwise bogus address — poisoning even when the
 *    ISP uses a different IP than the one in the default list.
 */
class Sinkhole(ranges: List<String> = DEFAULT_RANGES) {

    private val cidrs: List<Cidr> = ranges.mapNotNull { Cidr.parse(it) }

    /** True when [ip] is inside one of the configured suspect ranges. */
    fun isSuspect(ip: String): Boolean = cidrs.any { it.contains(ip) }

    /** IPv6 form of the same check (sinkhole IPv4 embedded in a prefix). */
    fun isSuspectV6(ip: String): Boolean =
        embeddedV4Candidates(ip).any { embedded -> cidrs.any { it.contains(embedded) } }

    companion object {

        /** The Iranian filtering sinkhole pool seen in device logs. */
        val DEFAULT_RANGES: List<String> = listOf("10.10.34.0/24")

        val NON_PUBLIC_RANGES: List<String> = listOf(
            "0.0.0.0/8",
            "10.0.0.0/8",
            "100.64.0.0/10", // CGNAT
            "127.0.0.0/8",
            "169.254.0.0/16",
            "172.16.0.0/12",
            "192.168.0.0/16",
            "224.0.0.0/4", // multicast
            "240.0.0.0/4"  // reserved / broadcast
        )

        private val nonPublic: List<Cidr> = NON_PUBLIC_RANGES.mapNotNull { Cidr.parse(it) }

        /** True for RFC1918 / CGNAT / loopback / link-local / reserved IPv4. */
        fun isPrivateOrBogon(ip: String): Boolean = nonPublic.any { it.contains(ip) }

        /** Single-label or private-TLD names are expected to resolve locally. */
        fun isPublicDomain(domain: String): Boolean {
            val d = DomainMatcher.normalize(domain)
            if (d.isEmpty() || !d.contains('.')) return false
            if (d.endsWith(".local") || d.endsWith(".lan") || d.endsWith(".home.arpa") ||
                d.endsWith(".internal") || d.endsWith(".invalid") || d.endsWith(".localhost")
            ) return false
            return Cidr.parseAddress(d) == null
        }

        /**
         * IPv4 embedded in an IPv6 answer: `::ffff:a.b.c.d` (v4-mapped) or
         * the low 32 bits of any other address. Iranian networks answer
         * blocked names with `2001:4188:2:600:10:10:34:36`, i.e. the v4
         * sinkhole 10.10.34.36 glued into a global prefix, so IPv4-only
         * checks miss it and apps try IPv6 first.
         */
        fun embeddedV4Candidates(ip: String): List<String> {
            if (!ip.contains(':')) return emptyList()
            if (ip.startsWith("::ffff:") && ip.contains('.')) {
                return listOf(ip.substringAfter("::ffff:"))
            }
            val groups = ip.substringBefore('/').split(':')
            val raw = groups.takeLast(4)
            val hex = raw.map { it.toIntOrNull(16) }
            if (hex.size != 4 || hex.any { it == null }) return emptyList()
            val h = hex.map { it!! }
            val out = ArrayList<String>(2)
            // Low 32 bits as a real IPv6 address would carry them.
            out += "${h[2] shr 8}.${h[2] and 0xFF}.${h[3] shr 8}.${h[3] and 0xFF}"
            // This ISP prints the dotted IPv4 octets as four decimal groups:
            // 2001:4188:2:600:10:10:34:36 means ... 10.10.34.36.
            val dec = raw.map { it.toIntOrNull(10) }
            if (dec.all { it != null && it in 0..255 }) {
                val d = dec.map { it!! }.joinToString(".")
                if (d != out[0]) out += d
            }
            return out
        }

        /**
         * A public name answered with a non-public address is poisoned DNS:
         * real public domains never live on RFC1918/CGNAT/loopback space.
         */
        fun isPoisonedAnswer(domain: String?, ip: String): Boolean {
            if (domain == null || !isPublicDomain(domain)) return false
            if (!ip.contains(':')) return isPrivateOrBogon(ip)
            return embeddedV4Candidates(ip).any { isPrivateOrBogon(it) }
        }
    }
}
