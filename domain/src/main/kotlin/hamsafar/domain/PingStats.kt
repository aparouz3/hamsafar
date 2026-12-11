package hamsafar.domain

/**
 * Why a ping failed, in terms a user can act on. The socket layer maps
 * exceptions onto these; the UI shows one localized line per reason.
 */
enum class PingFailure { TIMEOUT, AUTH_FAILED, REFUSED, UNREACHABLE, PROXY_ERROR, HTTP_ERROR }

/**
 * One measured round. `reachableMs` is the TCP connect to the proxy itself
 * (meaningless for 127.0.0.1 tunnels, it only proves the port is open).
 * `setupMs` is the proxy handshake, `responseMs` the time from request sent
 * to first response byte; `viaProxyMs` = setupMs + responseMs.
 */
data class PingSample(
    val reachableMs: Long? = null,
    val setupMs: Long? = null,
    val responseMs: Long? = null,
    val failure: PingFailure? = null
) {
    val viaProxyMs: Long? get() = if (setupMs != null && responseMs != null) setupMs + responseMs else null
}

/** Aggregated result of the 3 rounds a ping runs. */
data class PingResult(
    val samples: List<PingSample>,
    val testedAtEpochMs: Long
) {
    val failure: PingFailure? get() = samples.firstOrNull { it.failure != null }?.failure

    val reachabilityMs: Long? get() = median(samples.mapNotNull { it.reachableMs })
    val viaProxyMs: Long? get() = median(samples.mapNotNull { it.viaProxyMs })
    val setupMs: Long? get() = median(samples.mapNotNull { it.setupMs })
    val responseMs: Long? get() = median(samples.mapNotNull { it.responseMs })

    val ok: Boolean get() = failure == null && viaProxyMs != null
}

/** Median of the successful rounds; null when nothing succeeded. */
fun median(values: List<Long>): Long? {
    if (values.isEmpty()) return null
    val sorted = values.sorted()
    val mid = sorted.size / 2
    // Even counts average the two middle values; pings use 3 rounds, so this
    // only matters in tests and if ROUNDS ever changes.
    return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
}

object PingThresholds {
    const val GREEN_MS = 300L
    const val YELLOW_MS = 800L
}
