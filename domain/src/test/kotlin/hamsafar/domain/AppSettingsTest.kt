package hamsafar.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class AppSettingsTest {

    @Test
    fun defaultsAreDirectWithFakeDns() {
        val s = AppSettings()
        assertEquals(DefaultRoute.DIRECT, s.defaultRoute)
        assertEquals(DnsMode.FAKE_IP, s.dnsMode)
        assertEquals(RouteDecision.Direct, s.defaultAction())
    }

    @Test
    fun blockDefaultMapsToBlock() {
        val s = AppSettings(defaultRoute = DefaultRoute.BLOCK)
        assertEquals(RouteDecision.Block, s.defaultAction())
    }

    @Test
    fun killSwitchOverridesToBlock() {
        val s = AppSettings(defaultRoute = DefaultRoute.DIRECT, killSwitch = true)
        assertEquals(RouteDecision.Block, s.defaultAction())
    }

    @Test
    fun localProxyPortClampsToUnprivilegedRange() {
        assertEquals(10800, AppSettings().effectiveLocalProxyPort())
        assertEquals(9090, AppSettings(localProxyPort = 9090).effectiveLocalProxyPort())
        assertEquals(10800, AppSettings(localProxyPort = 80).effectiveLocalProxyPort())
        assertEquals(10800, AppSettings(localProxyPort = -1).effectiveLocalProxyPort())
        assertEquals(65535, AppSettings(localProxyPort = 65535).effectiveLocalProxyPort())
    }
}
