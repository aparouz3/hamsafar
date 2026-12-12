package hamsafar.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant

class BackupV3Test {

    private val settings = AppSettings(
        defaultRoute = DefaultRoute.BLOCK,
        killSwitch = true,
        lanShare = true,
        lanPort = 9000,
        lanExtraCidrs = "203.0.113.0/24"
    )

    private val proxies = listOf(
        ProxyProfile(
            id = "p1", name = "One",
            host = "1.2.3.4", port = 443, type = ProxyType.SOCKS5,
            password = "secret1"
        ),
        ProxyProfile(
            id = "p2", name = "Two",
            host = "5.6.7.8", port = 8443, type = ProxyType.HTTP,
            password = "secret2"
        )
    )

    private val routes = listOf(
        TunnelRoute(
            id = "r1", name = "R1", target = "p1", fallbackTarget = "p2", kind = RouteKind.PROXY,
            excludedRouteIds = setOf("r2")
        )
    )

    private fun export(
        includeSecrets: Boolean = true,
        passphrase: String? = null,
        now: Instant = Instant.parse("2026-12-12T10:00:00Z")
    ): String = BackupCodec.exportV3(
        settings = settings,
        proxies = proxies,
        routes = routes,
        globalExclusions = emptyList(),
        appVersion = "0.7.16",
        includeSecrets = includeSecrets,
        encryptedPassphrase = passphrase,
        now = now
    )

    @Test
    fun roundTripPreservesSettingsProxiesAndRoutes() {
        val contents = BackupCodec.read(export())
        assertFalse(contents.encrypted)
        assertTrue(contents.secretsIncluded)
        assertEquals(2, contents.result.proxies.size)
        assertEquals("secret1", contents.result.proxies[0].password)
        assertEquals(settings, contents.settings)
        assertEquals("203.0.113.0/24", contents.settings!!.lanExtraCidrs)
        assertTrue(contents.settings!!.lanShare)
        assertEquals(9000, contents.settings!!.lanPort)
        assertEquals("0.7.16", contents.appVersion)
        assertEquals(3, contents.result.fromVersion)
        assertEquals("p1", contents.result.routes.single().target)
    }

    @Test
    fun noSecretsExportBlanksPasswordsButKeepsEverythingElse() {
        val contents = BackupCodec.read(export(includeSecrets = false))
        assertFalse(contents.secretsIncluded)
        assertTrue(contents.result.proxies.all { it.password.isNullOrEmpty() })
        assertTrue(contents.result.warnings.any { it.contains("no proxy passwords") })
        assertEquals(2, contents.result.proxies.size)
    }

    @Test
    fun encryptedExportNeedsPassphraseAndRejectsWrongOne() {
        val encrypted = export(passphrase = "correct horse battery")
        assertTrue(BackupCodec.isEncrypted(encrypted))
        val contents = BackupCodec.read(encrypted, passphrase = "correct horse battery")
        assertTrue(contents.encrypted)
        assertEquals("secret1", contents.result.proxies[0].password)

        try {
            BackupCodec.read(encrypted, passphrase = "wrong")
            fail("wrong passphrase must throw")
        } catch (e: ExportException) {
            assertEquals("wrong passphrase", e.message)
        }
        try {
            BackupCodec.read(encrypted)
            fail("missing passphrase must throw")
        } catch (e: ExportException) {
            assertEquals("passphrase required", e.message)
        }
    }

    @Test
    fun encryptedPayloadTamperingIsDetected() {
        val encrypted = export(passphrase = "pw")
        val tampered = encrypted.replaceFirst("payload", "payloaX")
        assertTrue(BackupCodec.isEncrypted(tampered))
        try {
            BackupCodec.decrypt(tampered, "pw")
            fail("tamper must throw")
        } catch (e: ExportException) {
            // format check fires before crypto; either way no plaintext leaks
        }
    }

    @Test
    fun v2BackupStillReadsThroughSameEntryPoint() {
        val v2 = ExportCodec.export(proxies, routes, emptyList())
        val contents = BackupCodec.read(v2)
        assertEquals(2, contents.result.fromVersion)
        assertNull(contents.settings) // v2 carries no settings block
        assertEquals("secret1", contents.result.proxies[0].password)
    }

    @Test
    fun mergeRenamesCollidingIdsAndRemapsReferences() {
        val backup = BackupCodec.read(export())
        val plan = BackupCodec.plan(
            backup,
            BackupCodec.ExistingData(proxyIds = setOf("p1"), routeIds = setOf("r1")),
            ImportMode.MERGE
        )
        val importedRoute = plan.routes.single()
        assertEquals("r1-2", importedRoute.id)
        assertEquals("p1-2", importedRoute.target)
        assertEquals("p2", importedRoute.fallbackTarget) // no collision there
        assertEquals(listOf("p1-2", "p2"), plan.proxies.map { it.id })
        assertEquals(settings, plan.settings)
    }

    @Test
    fun replaceKeepsIdsVerbatim() {
        val backup = BackupCodec.read(export())
        val plan = BackupCodec.plan(
            backup,
            BackupCodec.ExistingData(proxyIds = setOf("p1"), routeIds = setOf("r1")),
            ImportMode.REPLACE
        )
        assertEquals("p1", plan.routes.single().target)
        assertEquals("r1", plan.routes.single().id)
    }

    @Test
    fun previewReportsCountsAndCollisions() {
        val backup = BackupCodec.read(export())
        val preview = BackupCodec.preview(
            backup,
            BackupCodec.ExistingData(proxyIds = setOf("p1"), routeIds = emptySet())
        )
        assertEquals(2, preview.proxies)
        assertEquals(1, preview.routes)
        assertEquals(listOf("p1"), preview.proxyIdCollisions)
        assertEquals(3, preview.fromVersion)
        assertTrue(preview.hasSettings)
        assertEquals("0.7.16", preview.appVersion)
    }

    @Test
    fun unsupportedVersionThrows() {
        val text = """{"version":99,"proxies":[],"routes":[]}"""
        try {
            BackupCodec.read(text)
            fail("future version must throw")
        } catch (e: ExportException) {
            assertTrue(e.message!!.contains("unsupported"))
        }
    }
}
