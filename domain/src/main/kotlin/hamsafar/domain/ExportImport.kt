package hamsafar.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * JSON backup format.
 *
 * v1 (<= 0.2.x) kept a flat `rules` list next to `proxies`. v2 stores routes
 * (include/exclude lists) plus global exclusions. Importing v1 runs
 * [LegacyMigration] so an old backup never loses rules.
 */
@Serializable
data class ExportV1(
    val version: Int = 1,
    val proxies: List<ProxyProfile> = emptyList(),
    val rules: List<LegacyRule> = emptyList()
)

@Serializable
data class ExportV2(
    val version: Int = 2,
    val proxies: List<ProxyProfile> = emptyList(),
    val routes: List<TunnelRoute> = emptyList(),
    val globalExclusions: List<RouteEntry> = emptyList()
)

data class ImportResult(
    val proxies: List<ProxyProfile>,
    val routes: List<TunnelRoute>,
    val globalExclusions: List<RouteEntry>,
    val fromVersion: Int,
    val warnings: List<String> = emptyList()
)

class ExportException(message: String, cause: Throwable? = null) : Exception(message, cause)

object ExportCodec {

    const val CURRENT_VERSION = 2

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun export(
        proxies: List<ProxyProfile>,
        routes: List<TunnelRoute>,
        globalExclusions: List<RouteEntry>
    ): String = json.encodeToString(
        ExportV2.serializer(),
        ExportV2(proxies = proxies, routes = routes, globalExclusions = globalExclusions)
    )

    /** Throws [ExportException] with a user-facing reason. */
    fun import(text: String): ImportResult {
        val root = runCatching { json.parseToJsonElement(text).jsonObject }
            .getOrElse { throw ExportException("not a JSON object", it) }
        val version = runCatching { root["version"]?.jsonPrimitive?.int }.getOrNull() ?: 1
        // A missing version means the oldest format (v1); the plain-JSON
        // encoder omits defaults, so older backups may not carry the field.

        return when (version) {
            1 -> {
                val v1 = runCatching { json.decodeFromJsonElement(ExportV1.serializer(), root) }
                    .getOrElse { throw ExportException("invalid v1 payload", it) }
                val proxyIds = v1.proxies.map { it.id }
                val migrated = LegacyMigration.migrate(v1.rules, proxyIds)
                val routes = if (v1.rules.isEmpty()) defaultRoutes(proxyIds) else migrated.routes
                ImportResult(
                    proxies = v1.proxies,
                    routes = routes,
                    globalExclusions = emptyList(),
                    fromVersion = 1,
                    warnings = migrated.warnings
                )
            }
            2 -> {
                val v2 = runCatching { json.decodeFromJsonElement(ExportV2.serializer(), root) }
                    .getOrElse { throw ExportException("invalid v2 payload", it) }
                ImportResult(
                    proxies = v2.proxies,
                    routes = if (v2.routes.isEmpty()) defaultRoutes(v2.proxies.map { it.id }) else v2.routes,
                    globalExclusions = v2.globalExclusions,
                    fromVersion = 2
                )
            }
            else -> throw ExportException("unsupported version $version")
        }
    }
}
