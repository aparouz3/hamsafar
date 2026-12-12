package hamsafar.domain

import kotlinx.serialization.Serializable

@Serializable
enum class ProxyType { SOCKS5, HTTP }

/**
 * A user-configured upstream proxy. Dialers (SOCKS5 / HTTP CONNECT) are
 * written in the data-plane layer; this type only carries configuration.
 *
 * [password] is plain text here because the app stores profiles in a
 * private app database; encryption at rest is a later hardening step.
 */
@Serializable
data class ProxyProfile(
    val id: String,
    val name: String,
    val type: ProxyType,
    val host: String,
    val port: Int,
    val username: String? = null,
    val password: String? = null,
    val enabled: Boolean = true,
    /**
     * Package of the app that provides this proxy (v2rayNG, MahsaNG, …).
     * Its own upstream traffic must never enter the tunnel: it is added to
     * the global app exclusions automatically, and flows from this package
     * routed to this profile are logged as `loop-suspect` and sent direct.
     */
    val providerApp: String? = null
) {
    init {
        require(id.isNotBlank()) { "proxy id must not be blank" }
        require(port in 1..65535) { "port out of range: $port" }
    }

    /** Host points at this device; its traffic can loop back into the tunnel. */
    fun isLocalHost(): Boolean {
        val h = host.trim().lowercase()
        return h == "127.0.0.1" || h == "localhost" || h == "::1" || h == "0.0.0.0"
    }

    fun sanitized(): ProxyProfile = copy(
        host = host.trim(),
        name = name.trim(),
        username = username?.takeIf { it.isNotBlank() },
        password = password?.takeIf { it.isNotEmpty() },
        providerApp = providerApp?.trim()?.takeIf { it.isNotEmpty() }
    )
}
