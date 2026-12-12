package hamsafar.engine.win

/**
 * The per-user WinINet proxy setting, as the `ProxyServer` registry-style
 * string plus its enable flag. Kept as a value type so the set/restore logic
 * is unit-testable without touching the registry.
 *
 * The `ProxyServer` format is documented at
 * https://learn.microsoft.com/en-us/windows/win32/wininet/option-flags
 * (INTERNET_OPTION_PROXY / INTERNET_PER_CONN_PROXY_SERVER): a list of
 * `protocol=host:port` separated by spaces or semicolons.
 */
data class SystemProxySpec(
    val enable: Boolean,
    val server: String
) {
    fun isEnabledWithServer(): Boolean = enable && server.isNotBlank()

    /** Appends/replaces entries for the given protocols. */
    fun merged(pairs: Map<String, String>): SystemProxySpec {
        val current = parse(server).toMutableList()
        for ((scheme, hp) in pairs) {
            val idx = current.indexOfFirst { it.startsWith("$scheme=", ignoreCase = true) }
            val item = "$scheme=$hp"
            if (idx >= 0) current[idx] = item else current.add(item)
        }
        return copy(enable = true, server = current.joinToString(";"))
    }

    /** Removes the protocols we injected, keeps everything else. */
    fun without(schemes: Set<String>): SystemProxySpec {
        val kept = parse(server).filterNot { item ->
            schemes.any { s -> item.startsWith("$s=", ignoreCase = true) }
        }
        return if (kept.isEmpty()) {
            SystemProxySpec(enable = false, server = "")
        } else {
            copy(server = kept.joinToString(";"))
        }
    }

    companion object {
        val DISABLED = SystemProxySpec(enable = false, server = "")

        fun parse(server: String): List<String> =
            server.split(';', ' ')
                .map { it.trim() }
                .filter { it.isNotEmpty() && it.contains('=') }

        /** Parses the snapshot string stored in the journal. */
        fun fromJournal(enable: Boolean?, server: String?): SystemProxySpec =
            SystemProxySpec(enable = enable ?: false, server = server.orEmpty())

        /** The exact values we set: both schemes on one loopback port. */
        fun forListener(port: Int, protocols: List<String> = listOf("http", "https", "socks")): Map<String, String> =
            protocols.associateWith { "127.0.0.1:$port" }
    }
}
