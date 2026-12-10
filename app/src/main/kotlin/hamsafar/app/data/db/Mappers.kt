package hamsafar.app.data.db

import hamsafar.domain.FlowInfo
import hamsafar.domain.ProxyProfile
import hamsafar.domain.ProxyType
import hamsafar.domain.RouteDecision
import hamsafar.domain.RoutingRule

// ---- list encoding ----------------------------------------------------------

private const val SEP = "\n"

internal fun encodeList(items: List<String>): String =
    items.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(SEP)

internal fun decodeList(raw: String): List<String> =
    if (raw.isBlank()) emptyList() else raw.split(SEP).map { it.trim() }.filter { it.isNotEmpty() }

// ---- rules ------------------------------------------------------------------

private const val ACTION_DIRECT = "DIRECT"
private const val ACTION_BLOCK = "BLOCK"
private const val ACTION_PROXY = "PROXY"

fun RuleEntity.toDomain(): RoutingRule = RoutingRule(
    id = id,
    enabled = enabled,
    apps = decodeList(apps),
    domains = decodeList(domains),
    ipCidrs = decodeList(ipCidrs),
    ports = decodeList(ports),
    protocols = decodeList(protocols)
        .mapNotNull { runCatching { FlowInfo.Protocol.valueOf(it.uppercase()) }.getOrNull() }
        .toSet(),
    action = when (actionType) {
        ACTION_PROXY -> RouteDecision.Proxy(requireNotNull(actionProxyId) { "proxy rule $id has no proxy id" })
        ACTION_BLOCK -> RouteDecision.Block
        else -> RouteDecision.Direct
    }
)

fun RoutingRule.toEntity(position: Int): RuleEntity {
    val (type, proxyId) = when (val a = action) {
        RouteDecision.Direct -> ACTION_DIRECT to null
        RouteDecision.Block -> ACTION_BLOCK to null
        is RouteDecision.Proxy -> ACTION_PROXY to a.profileId
    }
    return RuleEntity(
        id = id,
        enabled = enabled,
        apps = encodeList(apps),
        domains = encodeList(domains),
        ipCidrs = encodeList(ipCidrs),
        ports = encodeList(ports),
        protocols = protocols.joinToString(SEP) { it.name },
        actionType = type,
        actionProxyId = proxyId,
        position = position
    )
}

// ---- proxies ----------------------------------------------------------------

fun ProxyEntity.toDomain(): ProxyProfile = ProxyProfile(
    id = id,
    name = name,
    type = ProxyType.valueOf(type.uppercase()),
    host = host,
    port = port,
    username = username,
    password = password,
    enabled = enabled
)

fun ProxyProfile.toEntity(): ProxyEntity = ProxyEntity(
    id = id,
    name = name,
    type = type.name,
    host = host,
    port = port,
    username = username,
    password = password,
    enabled = enabled
)
