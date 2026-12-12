package hamsafar.app.data.db

import hamsafar.domain.FlowInfo
import hamsafar.domain.ProxyProfile
import hamsafar.domain.ProxyType
import hamsafar.domain.RouteKind
import hamsafar.domain.RouteEntry
import hamsafar.domain.TunnelRoute

// ---- list encoding ----------------------------------------------------------

private const val SEP = "\n"
private const val PROTO_SEP = ","

internal fun encodeList(items: List<String>): String =
    items.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(SEP)

internal fun decodeList(raw: String): List<String> =
    if (raw.isBlank()) emptyList() else raw.split(SEP).map { it.trim() }.filter { it.isNotEmpty() }

internal fun encodeProtocols(set: Set<FlowInfo.Protocol>): String =
    set.joinToString(PROTO_SEP) { it.name }

internal fun decodeProtocols(raw: String): Set<FlowInfo.Protocol> =
    if (raw.isBlank()) emptySet()
    else raw.split(PROTO_SEP)
        .mapNotNull { runCatching { FlowInfo.Protocol.valueOf(it.trim().uppercase()) }.getOrNull() }
        .toSet()

// ---- routes -----------------------------------------------------------------

internal const val LIST_INCLUDE = "INCLUDE"
internal const val LIST_EXCLUDE = "EXCLUDE"

fun RouteEntity.toDomain(entries: List<RouteEntryEntity>): TunnelRoute {
    fun typed(type: String) = entries
        // Only this route's entries: without the id filter every route showed
        // every entry of every other route (all lists looked identical).
        .filter { it.routeId == id && it.listType == type }
        .sortedBy { it.position }
        .map { it.toDomain() }
    return TunnelRoute(
        id = id,
        kind = RouteKind.valueOf(kind.uppercase()),
        name = name,
        target = target,
        includes = typed(LIST_INCLUDE),
        excludes = typed(LIST_EXCLUDE),
        enabled = enabled,
        fullInclude = fullInclude,
        fallbackTarget = fallbackTarget,
        excludedRouteIds = decodeList(excludedRouteIds).toSet()
    )
}

fun RouteEntryEntity.toDomain(): RouteEntry = RouteEntry(
    id = id,
    enabled = enabled,
    apps = decodeList(apps),
    domains = decodeList(domains),
    targets = decodeList(targets),
    ports = decodeList(ports),
    protocols = decodeProtocols(protocols)
)

fun TunnelRoute.toEntities(position: Int): List<Any> {
    fun rows(listType: String, list: List<RouteEntry>) = list.mapIndexed { index, entry ->
        RouteEntryEntity(
            id = entry.id,
            routeId = id,
            listType = listType,
            enabled = entry.enabled,
            position = index,
            apps = encodeList(entry.apps),
            domains = encodeList(entry.domains),
            targets = encodeList(entry.targets),
            ports = encodeList(entry.ports),
            protocols = encodeProtocols(entry.protocols)
        )
    }
    val route = RouteEntity(
        id = id,
        name = name,
        target = target,
        kind = kind.name,
        position = position,
        enabled = enabled,
        fullInclude = fullInclude,
        fallbackTarget = fallbackTarget,
        excludedRouteIds = encodeList(excludedRouteIds.toList())
    )
    return listOf(route) + rows(LIST_INCLUDE, includes) + rows(LIST_EXCLUDE, excludes)
}

// ---- global exclusions ------------------------------------------------------

fun GlobalExclusionEntity.toDomain(): RouteEntry = RouteEntry(
    id = id,
    enabled = enabled,
    apps = decodeList(apps),
    domains = decodeList(domains),
    targets = decodeList(targets),
    ports = decodeList(ports),
    protocols = decodeProtocols(protocols)
)

fun RouteEntry.toGlobalEntity(position: Int): GlobalExclusionEntity = GlobalExclusionEntity(
    id = id,
    enabled = enabled,
    position = position,
    apps = encodeList(apps),
    domains = encodeList(domains),
    targets = encodeList(targets),
    ports = encodeList(ports),
    protocols = encodeProtocols(protocols)
)

// ---- proxies ----------------------------------------------------------------

fun ProxyEntity.toDomain(): ProxyProfile = ProxyProfile(
    id = id,
    name = name,
    type = ProxyType.valueOf(type.uppercase()),
    host = host,
    port = port,
    username = username,
    password = password,
    enabled = enabled,
    providerApp = providerApp
)

fun ProxyProfile.toEntity(): ProxyEntity = ProxyEntity(
    id = id,
    name = name,
    type = type.name,
    host = host,
    port = port,
    username = username,
    password = password,
    enabled = enabled,
    providerApp = providerApp
)
