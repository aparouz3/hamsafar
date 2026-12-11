package hamsafar.domain

/**
 * Flow routing decision.
 *
 * - [Direct] send straight to internet (no proxy)
 * - [Proxy] send through the specified proxy profile; [fallbackProfileId]
 *   names a second profile to try when the first one is unreachable
 * - [Block] drop the connection
 */
sealed interface RouteDecision {
    data object Direct : RouteDecision
    data class Proxy(
        val profileId: String,
        val fallbackProfileId: String? = null
    ) : RouteDecision
    data object Block : RouteDecision
}
