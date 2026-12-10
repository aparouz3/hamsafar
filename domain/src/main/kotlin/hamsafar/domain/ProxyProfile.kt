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
    val enabled: Boolean = true
) {
    init {
        require(id.isNotBlank()) { "proxy id must not be blank" }
        require(port in 1..65535) { "port out of range: $port" }
    }

    fun sanitized(): ProxyProfile = copy(
        host = host.trim(),
        name = name.trim(),
        username = username?.takeIf { it.isNotBlank() },
        password = password?.takeIf { it.isNotEmpty() }
    )
}
