package hamsafar.app.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * List-type fields are stored as newline-joined strings: package names,
 * domains, CIDRs and port specs never contain newlines, so no escaping is
 * needed and the data stays greppable in `adb shell` dumps.
 * Protocols are stored as comma-joined enum names.
 */
@Entity(tableName = "proxies")
data class ProxyEntity(
    @PrimaryKey val id: String,
    val name: String,
    val type: String,
    val host: String,
    val port: Int,
    val username: String?,
    val password: String?,
    val enabled: Boolean,
    /** Package of the app providing this proxy; excluded from the tunnel. */
    val providerApp: String? = null
)

/**
 * One route. [target] is a proxy id for PROXY routes, or DIRECT/BLOCK.
 * Keys in [RouteEntryEntity] reference a rule by its own id, so several rules
 * can share one proxy.
 */
@Entity(tableName = "routes")
data class RouteEntity(
    @PrimaryKey val id: String,
    val name: String,
    val target: String,
    val kind: String,
    val position: Int,
    val enabled: Boolean,

    /** 1 = claims every flow no other route claimed (see TunnelRoute.fullInclude). */
    val fullInclude: Boolean = false,

    /** Optional fallback target tried when [target] is unreachable or gone. */
    val fallbackTarget: String = "",

    /**
     * v0.7.15 route isolation: newline-joined ids of routes this one must not
     * claim. Live references (evaluated from the other routes' includes),
     * never a copy of their rules. Empty = isolation off for this route.
     */
    val excludedRouteIds: String = ""
)

/** One include/exclude entry belonging to a route. [listType] is INCLUDE or EXCLUDE. */
@Entity(tableName = "route_entries")
data class RouteEntryEntity(
    @PrimaryKey val id: String,
    val routeId: String,
    val listType: String,
    val enabled: Boolean,
    val position: Int,
    val apps: String,
    val domains: String,
    val targets: String,
    val ports: String,
    val protocols: String
)

/** Route that excludes traffic from the whole tunnel; matches go DIRECT. */
@Entity(tableName = "global_exclusions")
data class GlobalExclusionEntity(
    @PrimaryKey val id: String,
    val enabled: Boolean,
    val position: Int,
    val apps: String,
    val domains: String,
    val targets: String,
    val ports: String,
    val protocols: String
)
