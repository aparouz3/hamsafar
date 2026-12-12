package hamsafar.desktop

import hamsafar.domain.AppSettings
import kotlinx.serialization.Serializable

/** Capture mode. SYSTEM_PROXY needs no admin rights; TUN needs elevation. */
enum class CaptureMode { SYSTEM_PROXY, TUN }

/** IPv6 policy for TUN mode. DROP is the Stage 1 default. */
enum class Ipv6Policy { DROP, ROUTE }

/**
 * Windows-only settings that have no Android equivalent. Everything else
 * (routes, proxies, AppSettings) shares the Android model verbatim.
 */
@Serializable
data class DesktopSettings(
    val captureMode: CaptureMode = CaptureMode.TUN,
    val ipv6Policy: Ipv6Policy = Ipv6Policy.DROP,
    /** Manual tunnel subnet override ("100.64.0.0/24"); empty = auto-pick. */
    val tunnelSubnetOverride: String = "",
    /** Kill switch: when the engine dies, keep routes and drop traffic. */
    val killSwitch: Boolean = false,
    /** Short fake-DNS TTL on desktop (seconds). */
    val fakeDnsTtlSec: Int = 60,
    /** Optional mode: pin the fake DNS on every active adapter (journaled). */
    val forceDnsEverywhere: Boolean = false,
    /** Language: "en" or "fa". */
    val language: String = "en",
    /** Local listener port for system-proxy mode. */
    val systemProxyPort: Int = AppSettings.DEFAULT_LOCAL_PROXY_PORT,
    /** Normalise flow owners to `exe:<file>` on desktop (always true). */
    val normalizeExeIds: Boolean = true
)
