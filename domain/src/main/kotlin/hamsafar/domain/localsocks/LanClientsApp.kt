package hamsafar.domain.localsocks

/**
 * The "LAN clients" pseudo-app (v0.7.16): connections arriving from the
 * LAN-sharing listener carry no real package, so they are attributed to
 * this synthetic package name. It behaves like any other app in route
 * matching — a route can include `shahrah.lan.clients` and send a
 * friend's traffic through a chosen proxy — and it can never collide
 * with a real installed package (no app ships that name), nor with the
 * TUN/own-network addresses (the server refuses own addresses first).
 */
object LanClientsApp {
    const val PACKAGE = "shahrah.lan.clients"
    const val DISPLAY_NAME = "LAN clients"

    /** What the app picker shows for the pseudo-app. */
    const val DESCRIPTION_KEY = "pseudo_lan_clients"
}
