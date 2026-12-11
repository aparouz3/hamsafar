package hamsafar.domain

/**
 * Information available at routing time for a single flow.
 *
 * The TCP/IP layer above the TUN interface fills this in for every new
 * connection before any bytes are forwarded; the router then decides which
 * route (proxy / DIRECT / BLOCK) carries that flow.
 *
 * [domain] is set when [dstIp] came from the fake-DNS pool, i.e. the app
 * resolved the name locally and the real DNS query never left the device.
 */
data class FlowInfo(
    val protocol: Protocol,
    val srcIp: String,
    val dstIp: String,
    val srcPort: Int,
    val dstPort: Int,
    val uid: Int,
    val packageName: String?,
    val domain: String? = null
) {
    enum class Protocol { TCP, UDP }
}
