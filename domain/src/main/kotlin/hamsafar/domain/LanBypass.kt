package hamsafar.domain

/**
 * Ranges that should normally never enter the tunnel. Generated (not stored)
 * so the global-exclusions screen can show them read-only and the toggle in
 * settings stays the single source of truth.
 */
object LanBypass {

    val RANGES = listOf(
        "10.0.0.0/8",
        "172.16.0.0/12",
        "192.168.0.0/16",
        "169.254.0.0/16",
        "fc00::/7",
        "fe80::/10"
    )

    fun entries(): List<RouteEntry> = RANGES.map { range ->
        RouteEntry(id = "lan:$range", targets = listOf(range))
    }
}
