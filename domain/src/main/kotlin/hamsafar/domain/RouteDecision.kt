package hamsafar.domain

/**
 * Flow routing decision.
 *
 * - [Direct] send straight to internet (no proxy)
 * - [Proxy] send through the specified proxy profile
 * - [Block] drop the connection
 */
sealed interface RouteDecision {
    data object Direct : RouteDecision
    data class Proxy(val profileId: String) : RouteDecision
    data object Block : RouteDecision
}