package hamsafar.domain

/**
 * Fake-IP allocator for DNS-leak-free domain routing.
 *
 * Every domain the app resolves internally gets a synthetic address from
 * 198.18.0.0/15 (RFC 2544 benchmark range, guaranteed not to collide with
 * public space). The TUN stack answers DNS itself, hands the app the fake
 * address, and when a flow to that address appears the engine looks up the
 * original domain and dials the proxy with SOCKS5 ATYP_DOMAIN /
 * HTTP CONNECT host:port. The real DNS query never leaves the device.
 *
 * Allocation is deterministic (FNV-1a of the domain, linear probing), so
 * the same domain maps to the same fake IP for the lifetime of the entry,
 * and does not churn the mapping when entries are re-resolved.
 *
 * [nowMs] is injectable for tests.
 */
class FakeDns(
    poolBase: String = "198.18.0.0",
    private val poolPrefix: Int = 15,
    private val capacity: Int = 4096,
    private val ttlMs: Long = 60L * 60L * 1000L
) {
    private val poolSize: Int = 1 shl (32 - poolPrefix)
    private val baseInt: Long = ipv4ToLong(poolBase)

    init {
        require(poolPrefix in 8..30) { "poolPrefix out of range: $poolPrefix" }
        require(capacity in 1..poolSize) { "capacity must be within the pool" }
    }

    private class Entry(val domain: String, val ip: String, val allocatedAtMs: Long)

    private val byDomain = LinkedHashMap<String, Entry>(capacity * 2)
    private val byIp = arrayOfNulls<String>(poolSize)

    /**
     * Returns the fake IP for [domain], allocating it on first use.
     * Returns null for names that must never be faked: single-label
     * hostnames, mDNS/.local, private-use TLDs, and invalid names.
     */
    @Synchronized
    fun resolve(domain: String, nowMs: Long = System.currentTimeMillis()): String? {
        val d = DomainMatcher.normalize(domain)
        if (!isFakeable(d)) return null
        val existing = byDomain[d]
        if (existing != null && !expired(existing, nowMs)) return existing.ip
        if (existing != null) removeEntry(existing)

        var index = (fnv1a(d) ushr (32 - poolPrefix)) and (poolSize - 1)
        var probes = 0
        while (probes < poolSize && byIp[index] != null) {
            index = (index + 1) and (poolSize - 1)
            probes++
        }
        if (probes >= poolSize) return null // pool exhausted; caller falls back to real DNS

        while (byDomain.size >= capacity) {
            val eldest = byDomain.entries.firstOrNull() ?: break
            removeEntry(eldest.value)
        }

        val ip = longToIpv4(baseInt + index)
        val entry = Entry(d, ip, nowMs)
        byDomain[d] = entry
        byIp[index] = d
        return ip
    }

    /** Domain that owns [ip], or null when the IP was not allocated here or has expired. */
    @Synchronized
    fun reverseLookup(ip: String, nowMs: Long = System.currentTimeMillis()): String? {
        val idx = indexOf(ip) ?: return null
        val d = byIp[idx] ?: return null
        val entry = byDomain[d] ?: return null
        if (entry.ip != ip) return null
        if (expired(entry, nowMs)) {
            removeEntry(entry)
            return null
        }
        return d
    }

    @Synchronized
    fun evictExpired(nowMs: Long = System.currentTimeMillis()) {
        val it = byDomain.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next().value
            if (expired(entry, nowMs)) {
                val idx = indexOf(entry.ip)
                if (idx != null) byIp[idx] = null
                it.remove()
            } else {
                break // insertion-ordered: first fresh entry ends the scan
            }
        }
    }

    @Synchronized
    fun clear() {
        byDomain.clear()
        byIp.fill(null)
    }

    @Synchronized
    fun size(): Int = byDomain.size

    fun poolSize(): Int = poolSize

    private fun expired(entry: Entry, nowMs: Long): Boolean = nowMs - entry.allocatedAtMs >= ttlMs

    private fun removeEntry(entry: Entry) {
        byDomain.remove(entry.domain)
        val idx = indexOf(entry.ip)
        if (idx != null) byIp[idx] = null
    }

    private fun indexOf(ip: String): Int? {
        val n = ipv4ToLong(ip)
        val offset = n - baseInt
        if (offset < 0 || offset >= poolSize) return null
        return offset.toInt()
    }

    internal companion object {
        private val NON_FAKEABLE_SUFFIXES = listOf(
            ".local", ".lan", ".home.arpa", ".internal", ".invalid", ".test", ".localhost"
        )

        fun isFakeable(domain: String): Boolean {
            if (domain.isEmpty() || domain.length > 253) return false
            if (!domain.contains('.')) return false // single label = local/mDNS
            if (domain == "localhost") return false
            if (NON_FAKEABLE_SUFFIXES.any { domain == it.substring(1) || domain.endsWith(it) }) return false
            if (domain.any { it.isWhitespace() || it == '/' || it == '\\' || it == '@' }) return false
            val labels = domain.split('.')
            if (labels.any { it.isEmpty() || it.length > 63 || it.startsWith("-") || it.endsWith("-") }) return false
            // Reject bare IP literals: they are never dialed as domains.
            if (Cidr.parseAddress(domain) != null) return false
            return true
        }

        fun fnv1a(s: String): Int {
            var hash = 0x811C9DC5.toInt()
            for (ch in s) {
                hash = hash xor ch.code
                hash *= 0x01000193
            }
            return hash
        }

        fun ipv4ToLong(ip: String): Long {
            val parts = ip.split(".")
            require(parts.size == 4) { "not an IPv4 literal: $ip" }
            var n = 0L
            for (p in parts) {
                val v = p.toIntOrNull() ?: throw IllegalArgumentException("not an IPv4 literal: $ip")
                require(v in 0..255) { "not an IPv4 literal: $ip" }
                n = (n shl 8) or v.toLong()
            }
            return n
        }

        fun longToIpv4(n: Long): String =
            "${(n ushr 24) and 0xFF}.${(n ushr 16) and 0xFF}.${(n ushr 8) and 0xFF}.${n and 0xFF}"
    }
}
