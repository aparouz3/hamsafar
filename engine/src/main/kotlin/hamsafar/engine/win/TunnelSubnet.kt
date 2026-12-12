package hamsafar.engine.win

import hamsafar.domain.Cidr

/**
 * Picks the tunnel's own IPv4 /24 at connect time.
 *
 * Windows desktops commonly sit inside 10/8, 172.16/12 (Docker, WSL, Hyper-V)
 * or 192.168/16 (home LANs), so a hard-coded subnet is a conflict waiting to
 * happen — the same class of bug as the Android 172.19.0.0/16-inside-172.16/12
 * overlap. Candidates are tried in order and the first one that overlaps
 * nothing in the current route table wins.
 *
 * The fake-DNS pool (198.18.0.0/15) is not a candidate and never needs to be:
 * it is only ever a destination inside the tunnel, never an on-link subnet.
 */
object TunnelSubnet {

    /**
     * Ordered candidates: 100.64/10 carrier-grade NAT space first (rarely used
     * on desktops), then documentation/benchmark space, then 192.0.2.0/24
     * look-alikes from the Android defaults.
     */
    val CANDIDATES: List<String> = listOf(
        "100.64.0.0/24", "100.65.0.0/24", "100.66.0.0/24", "100.67.0.0/24",
        "198.19.255.0/24",
        "192.0.2.0/24", "192.0.2.64/24",
        "203.0.113.0/24"
    )

    data class Pick(val network: String, val prefix: Int, val hostAddress: String, val dnsAddress: String)

    /**
     * @param taken every on-link / connected route prefix currently present
     *        (IPv4), so the result cannot collide with the machine's LANs.
     * @param override user-chosen /24 ("10.99.0.0/24"); used as-is when it
     *        does not collide, else fallback to candidates with a warning.
     */
    fun pick(taken: List<Cidr>, override: String? = null): Pick {
        val ov = override?.let { Cidr.parse(it) }
        if (ov != null && taken.none { it.overlaps(ov) }) return toPick(ov)
        for (candidate in CANDIDATES) {
            val cidr = Cidr.parse(candidate) ?: continue
            if (taken.none { it.overlaps(cidr) }) return toPick(cidr)
        }
        // Every candidate collides: fall back to the last one but keep going;
        // the connect flow logs the conflict loudly.
        return toPick(Cidr.parse(CANDIDATES.last())!!)
    }

    /** True when [network] overlaps any [taken] prefix. */
    fun conflicts(network: String, taken: List<Cidr>): Boolean {
        val cidr = Cidr.parse(network) ?: return true
        return taken.any { it.overlaps(cidr) }
    }

    private fun toPick(cidr: Cidr): Pick {
        val base = cidr.baseInt()
        val host = "${(base ushr 24) and 0xff}.${(base ushr 16) and 0xff}.${(base ushr 8) and 0xff}.1"
        val dns = "${(base ushr 24) and 0xff}.${(base ushr 16) and 0xff}.${(base ushr 8) and 0xff}.2"
        return Pick(cidr.toString(), cidr.prefixBits, host, dns)
    }
}
