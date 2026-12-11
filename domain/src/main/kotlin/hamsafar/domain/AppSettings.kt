package hamsafar.domain

/**
 * Default route for flows that match no route.
 * Proxy defaults are per-route; the fallback is always direct-or-block.
 */
enum class DefaultRoute {
    DIRECT,
    BLOCK;

    fun toRouteDecision(): RouteDecision = when (this) {
        DIRECT -> RouteDecision.Direct
        BLOCK -> RouteDecision.Block
    }
}

/** How DNS queries from apps are handled. */
enum class DnsMode {
    /** Answer locally with fake IPs from 198.18.0.0/15, no DNS leaves the device. */
    FAKE_IP,

    /** Forward DNS through the normal routing routes (can leak to the underlying network). */
    ROUTED
}

/**
 * App-wide settings. Kill switch: when the selected proxy is unreachable,
 * block instead of falling back to direct.
 */
data class AppSettings(
    val defaultRoute: DefaultRoute = DefaultRoute.DIRECT,
    val killSwitch: Boolean = false,
    val udpOverProxy: Boolean = false,
    val dnsMode: DnsMode = DnsMode.FAKE_IP,
    /** Bypass LAN/private ranges; the ranges are generated, not stored. */
    val lanBypass: Boolean = true,
    /** Ping every proxy when the list opens; off by default (noisy traffic). */
    val autoPingOnList: Boolean = false,
    val sortByLatency: Boolean = false,
    /**
     * Local SOCKS5 listener the tunnel exposes on loopback. Apps (and
     * routes pointing at 127.0.0.1) can use it; changing it needs a
     * tunnel restart.
     */
    val localProxyPort: Int = DEFAULT_LOCAL_PROXY_PORT
) {
    /** Route decision applied to flows that match no route. */
    fun defaultAction(): RouteDecision =
        if (killSwitch) RouteDecision.Block else defaultRoute.toRouteDecision()

    /** Port clamped to the unprivileged range, for building the listener. */
    fun effectiveLocalProxyPort(): Int =
        localProxyPort.takeIf { it in 1024..65535 } ?: DEFAULT_LOCAL_PROXY_PORT

    companion object {
        const val DEFAULT_LOCAL_PROXY_PORT = 10800
    }
}
