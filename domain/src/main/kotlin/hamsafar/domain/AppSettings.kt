package hamsafar.domain

import kotlinx.serialization.Serializable

/**
 * Default route for flows that match no route.
 * Proxy defaults are per-route; the fallback is always direct-or-block.
 */
@Serializable
enum class DefaultRoute {
    DIRECT,
    BLOCK;

    fun toRouteDecision(): RouteDecision = when (this) {
        DIRECT -> RouteDecision.Direct
        BLOCK -> RouteDecision.Block
    }
}

/** UI appearance (v0.7.16). System follows the OS dark-mode switch. */
@Serializable
enum class Appearance {
    SYSTEM,
    LIGHT,
    DARK
}

/** How DNS queries from apps are handled. */
@Serializable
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
@Serializable
data class AppSettings(
    val defaultRoute: DefaultRoute = DefaultRoute.DIRECT,
    val killSwitch: Boolean = false,
    val udpOverProxy: Boolean = false,
    val dnsMode: DnsMode = DnsMode.FAKE_IP,
    /** Bypass LAN/private ranges; the ranges are generated, not stored. */
    val lanBypass: Boolean = true,
    /**
     * Auto-isolate (v0.7.15): when on, every route implicitly excludes the
     * include rules of every route above it in list (priority) order, so a
     * connection can never match two routes. Off by default: a profile
     * saved by v0.7.14 loads with identical routing semantics.
     */
    val autoIsolate: Boolean = false,
    /** Ping every proxy when the list opens; off by default (noisy traffic). */
    val autoPingOnList: Boolean = false,
    val sortByLatency: Boolean = false,
    /**
     * Local SOCKS5 listener the tunnel exposes on loopback. Apps (and
     * routes pointing at 127.0.0.1) can use it; changing it needs a
     * tunnel restart.
     */
    val localProxyPort: Int = DEFAULT_LOCAL_PROXY_PORT,
    /**
     * Block QUIC (UDP 443) so apps fall back to TCP quickly. Without it,
     * Chrome/YouTube spend seconds on QUIC attempts that the tunnel cannot
     * carry until real UDP-over-proxy exists.
     */
    val blockQuic: Boolean = true,
    /**
     * Comma-separated CIDRs treated as ISP DNS-poisoning sinkholes. Flows to
     * these addresses are decided by app + domain only and never dialed
     * directly. Default is the Iranian filtering pool seen in device logs.
     */
    val suspectSinkholeCidrs: String = "10.10.34.0/24",
    /**
     * When a domain's DNS answer is a sinkhole and the route says DIRECT,
     * send the flow through the first enabled proxy instead of dialing a
     * dead address.
     */
    val poisonedDnsFallback: Boolean = true,
    /**
     * v0.7.13 legacy behaviour: hold real-IP flows and read the TLS
     * ClientHello before dialing, so domain rules can decide them. OFF by
     * default — with fake-IP on for every domain, the domain is already
     * known before the flow exists, and SNI-wait only adds latency and
     * fragile buffering. Kept as a switch for on-device comparison.
     */
    val legacySniWait: Boolean = false,
    /** Newline-separated URLs used by the in-app "Test sites" self-test. */
    val testUrls: String = DEFAULT_TEST_URLS,
    /**
     * v0.7.16 LAN sharing. When on, a second listener accepts SOCKS5 and
     * HTTP-proxy clients from the hotspot/Wi-Fi network and routes their
     * connections through this same route table. Off by default — and a
     * profile saved by v0.7.15 loads with identical behaviour.
     */
    val lanShare: Boolean = false,
    /** Port of the LAN listener (both SOCKS5 and HTTP answer on it). */
    val lanPort: Int = DEFAULT_LAN_PORT,
    /** Username/password auth for LAN clients; on by default. */
    val lanAuth: Boolean = true,
    val lanUsername: String = DEFAULT_LAN_USERNAME,
    /** Random password generated on first enable; empty never authenticates. */
    val lanPassword: String = "",
    /**
     * Only accept clients from RFC1918 / link-local / CGNAT sources and the
     * extra ranges below. Off means any source the listener can reach.
     */
    val lanAllowPrivate: Boolean = true,
    /** Comma/space separated extra CIDRs accepted in addition to private ones. */
    val lanExtraCidrs: String = "",
    /** 0 = unlimited. */
    val lanMaxConnections: Int = 256,
    /** Close idle client connections after this many seconds; 0 = never. */
    val lanIdleTimeoutSec: Int = 300,
    /** In-app light/dark override; SYSTEM follows the OS switch. */
    val appearance: Appearance = Appearance.SYSTEM
) {
    /** Route decision applied to flows that match no route. */
    fun defaultAction(): RouteDecision =
        if (killSwitch) RouteDecision.Block else defaultRoute.toRouteDecision()

    /** Port clamped to the unprivileged range, for building the listener. */
    fun effectiveLocalProxyPort(): Int =
        localProxyPort.takeIf { it in 1024..65535 } ?: DEFAULT_LOCAL_PROXY_PORT

    /** Port clamped to the unprivileged range, for building the listener. */
    fun effectiveLanPort(): Int =
        lanPort.takeIf { it in 1024..65535 } ?: DEFAULT_LAN_PORT

    /** Effective connection cap; non-positive means unlimited. */
    fun effectiveLanMaxConnections(): Int =
        if (lanMaxConnections > 0) lanMaxConnections else 0

    /** Parsed extra source ranges, robust to user typos. */
    fun lanExtraCidrList(): List<String> =
        lanExtraCidrs.split(',', ' ', ';', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() && Cidr.parse(it) != null }

    /** Whether auth can succeed at all (password must be non-empty). */
    fun lanAuthActive(): Boolean = lanAuth && lanPassword.isNotEmpty()

    /** Parsed suspect sinkhole ranges, robust to user typos. */
    fun suspectSinkholes(): hamsafar.domain.Sinkhole =
        hamsafar.domain.Sinkhole(
            suspectSinkholeCidrs.split(',', ' ', ';')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        )

    companion object {
        const val DEFAULT_LOCAL_PROXY_PORT = 10800
        /** LAN listener default; distinct from loopback so the two are easy to tell apart in logs. */
        const val DEFAULT_LAN_PORT = 10801
        const val DEFAULT_LAN_USERNAME = "shahrah"

        val DEFAULT_TEST_URLS: String = listOf(
            "https://www.google.com/generate_204",
            "https://claude.ai",
            "https://chatgpt.com",
            "https://x.com"
        ).joinToString("\n")

        /** Parsed [testUrls], robust to blank input. */
        fun parseTestUrls(raw: String): List<String> =
            raw.split('\n', ',', ' ')
                .map { it.trim() }
                .filter { it.startsWith("http://") || it.startsWith("https://") }
                .ifEmpty { DEFAULT_TEST_URLS.lines() }
    }
}
