package hamsafar.desktop.win

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parsing tests for the `netsh` text the Windows data plane consumes. They run
 * as plain JVM tests on any OS: only the text is parsed, no Windows call is
 * made. The sample lines are copied verbatim from `netsh interface ipv4 show
 * route level=normal` on Windows 11 (English), including the header and the
 * `On-link` gateway form.
 */
class WinNetworkParseTest {

    private val routeOutput = """
        Publish  Type      Met  Prefix                    Idx  Gateway/Interface Name
        -------  --------  ---  ------------------------  ---  ------------------------
        No       Manual    256  0.0.0.0/0                  25  192.168.1.1
        No       Manual    256  127.0.0.0/8                 1  On-link
        No       Manual    256  127.0.0.1/32                1  On-link
        No       Manual    256  192.168.1.0/24             25  On-link
        No       Manual     25  100.64.0.0/24              52  On-link
    """.trimIndent()

    @Test
    fun routesParseAllColumns() {
        val routes = NetshNetwork.parseRoutes(routeOutput)
        assertEquals(5, routes.size)
        assertEquals("0.0.0.0/0", routes[0].prefix)
        assertEquals(25, routes[0].ifIndex)
        assertEquals(256, routes[0].metric)
        assertEquals("127.0.0.0/8", routes[1].prefix)
        assertEquals(1, routes[1].ifIndex)
        assertEquals("100.64.0.0/24", routes[4].prefix)
        assertEquals(25, routes[4].metric)
    }

    @Test
    fun headerAndGarbageAreSkipped() {
        val routes = NetshNetwork.parseRoutes("Publish Type Met Prefix Idx Gateway/Interface Name\n\nnoise noise 1 x 2 3\n")
        assertTrue(routes.isEmpty())
    }

    private val dnsOutput = """
        Configuration for interface "Ethernet"
            DNS servers configured through DHCP:  None
            Register with which suffix:           Primary only

        Configuration for interface "Shahrah"
            Statically Configured DNS Servers:    100.64.0.2
            Register with which suffix:           None
    """.trimIndent()

    @Test
    fun dnsServersAreDottedQuadsOnly() {
        val servers = NetshNetwork.parseDnsServers(dnsOutput)
        assertEquals(listOf("100.64.0.2"), servers)
    }

    @Test
    fun unicastInterfaceValueIsNetworkByteOrder() {
        // Docs: the interface index must be in network byte order; 52 is
        // 0x00000034, so on the wire it is 0x34000000.
        assertEquals(0x34000000, WindowsSocketProtector.unicastIfValue(52))
        assertEquals(0x01000000, WindowsSocketProtector.unicastIfValue(1))
    }
}
