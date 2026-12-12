package hamsafar.desktop

import hamsafar.domain.AppSettings
import hamsafar.domain.BackupCodec
import hamsafar.domain.DefaultRoute
import hamsafar.domain.ExportCodec
import hamsafar.domain.ProxyProfile
import hamsafar.domain.DnsMode
import hamsafar.domain.RouteEntry
import hamsafar.domain.TunnelRoute
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Windows settings store: one versioned JSON file under
 * %APPDATA%\Shahrah\settings.json, written atomically (temp file + rename)
 * with two rotating backups (.bak1, .bak2). No Room, no database.
 *
 * The file reuses the domain models so an Android export (ExportV3) imports
 * here directly and a desktop export works on Android.
 */
@Serializable
data class DesktopStoreFile(
    val version: Int = 1,
    val appSettings: AppSettings = AppSettings(),
    val desktop: DesktopSettings = DesktopSettings(),
    val proxies: List<ProxyProfile> = emptyList(),
    val routes: List<TunnelRoute> = emptyList(),
    val globalExclusions: List<RouteEntry> = emptyList()
)

class DesktopStore(private val dir: File) {

    val settingsFile: File get() = File(dir, "settings.json")
    private val bak1 get() = File(dir, "settings.json.bak1")
    private val bak2 get() = File(dir, "settings.json.bak2")

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    @Volatile
    var data: DesktopStoreFile = load()
        private set

    fun load(): DesktopStoreFile {
        for (candidate in listOf(settingsFile, bak1, bak2)) {
            if (!candidate.isFile) continue
            val parsed = runCatching {
                json.decodeFromString<DesktopStoreFile>(candidate.readText(Charsets.UTF_8))
            }.getOrNull() ?: continue
            data = parsed
            return parsed
        }
        return DesktopStoreFile()
    }

    /** Atomically replaces the settings file, rotating both backups. */
    fun save(next: DesktopStoreFile) {
        dir.mkdirs()
        data = next
        val text = json.encodeToString(DesktopStoreFile.serializer(), next)
        val tmp = File(dir, ".settings.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        rotate()
        try {
            Files.move(tmp.toPath(), settingsFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), settingsFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun rotate() {
        if (bak1.isFile) {
            bak2.delete()
            bak1.copyTo(bak2, overwrite = true)
        }
        if (settingsFile.isFile) settingsFile.copyTo(bak1, overwrite = true)
    }

    fun update(transform: (DesktopStoreFile) -> DesktopStoreFile) {
        save(transform(data))
    }

    // ------------------------------------------------------------ backups

    /** Export in the shared BackupV3 format so Android reads it verbatim. */
    fun exportBackup(
        passphrase: String? = null,
        includeSecrets: Boolean = true,
        appVersion: String = "0.1.0"
    ): String = BackupCodec.exportV3(
        settings = data.appSettings,
        proxies = data.proxies,
        routes = data.routes,
        globalExclusions = data.globalExclusions,
        appVersion = appVersion,
        includeSecrets = includeSecrets,
        encryptedPassphrase = passphrase
    )

    /**
     * Import shared-format backup text (v1/v2/v3, plain or encrypted).
     * Entries for the other platform's apps are kept (they simply never
     * match here) so a round-trip Android <-> Windows loses nothing.
     * Returns human-readable outcome notes for the UI.
     */
    fun importBackup(text: String, passphrase: String? = null): ImportOutcome {
        val contents = BackupCodec.read(text, passphrase)
        val warnings = contents.result.warnings.toMutableList()
        val importedSettings = contents.settings
        val newSettings = when {
            importedSettings == null -> data.appSettings
            contents.secretsIncluded -> importedSettings
            else -> data.appSettings.copy(
                defaultRoute = importedSettings.defaultRoute,
                dnsMode = importedSettings.dnsMode,
                lanBypass = importedSettings.lanBypass,
                blockQuic = importedSettings.blockQuic,
                autoIsolate = importedSettings.autoIsolate,
                appearance = importedSettings.appearance
            )
        }
        val proxies = contents.result.proxies.map { it.sanitized() }
        val routes = contents.result.routes.map { route ->
            route.copy(
                includes = route.includes.map { sanitizeEntry(it) },
                excludes = route.excludes.map { sanitizeEntry(it) }
            )
        }
        val exclusions = contents.result.globalExclusions.map { sanitizeEntry(it) }
        val platformNotes = platformEntryNotes(routes, exclusions)
        warnings += platformNotes

        save(
            data.copy(
                appSettings = newSettings,
                proxies = proxies,
                routes = routes,
                globalExclusions = exclusions
            )
        )
        return ImportOutcome(warnings)
    }

    private fun platformEntryNotes(routes: List<TunnelRoute>, exclusions: List<RouteEntry>): List<String> {
        var exe = 0
        var pkg = 0
        val entries = routes.flatMap { it.includes + it.excludes } + exclusions
        for (entry in entries) {
            for (app in entry.apps) {
                if (app.startsWith("exe:", ignoreCase = true)) exe++ else pkg++
            }
        }
        val isWindows = System.getProperty("os.name")?.contains("win", ignoreCase = true) == true
        return buildList {
            if (isWindows && pkg > 0) {
                add("$pkg Android package rule(s) kept; they never match on Windows.")
            }
            if (!isWindows && exe > 0) {
                add("$exe Windows exe rule(s) kept; they never match on Android.")
            }
        }
    }

    data class ImportOutcome(val warnings: List<String>)
}

/** Sanitizes one rule entry through the shared validator (domain). */
private fun sanitizeEntry(entry: RouteEntry): RouteEntry =
    hamsafar.domain.EntryValidator.sanitize(entry)

object WindowsPaths {
    fun appDataDir(): File {
        val base = System.getenv("APPDATA")?.takeIf { it.isNotBlank() }
            ?: (System.getProperty("user.home") + "\\AppData\\Roaming")
        return File(base, "Shahrah")
    }

    fun localDataDir(): File {
        val base = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
            ?: (System.getProperty("user.home") + "\\AppData\\Local")
        return File(base, "Shahrah")
    }

    fun logsDir(): File = File(localDataDir(), "logs")
}
