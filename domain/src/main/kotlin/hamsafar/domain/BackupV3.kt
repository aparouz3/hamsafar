package hamsafar.domain

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * v0.7.16 backup format (version 3).
 *
 * Adds what v2 could not carry: the [AppSettings] blob (LAN sharing,
 * appearance, DNS mode, …) and provenance (app name/version, export time).
 * Two layers wrap it:
 *
 *  - **Secrets.** `includeSecrets=false` blanks every proxy password and
 *    the LAN password, so a file can be shared for inspection without
 *    leaking credentials.
 *  - **Optional encryption.** A password turns the v3 JSON into an
 *    [EncryptedEnvelope]: PBKDF2-HMAC-SHA256 (drawn from the
 *    passphrase) → AES-256-GCM. Wrong password or tampering throws
 *    [ExportException] ("wrong passphrase"), never garbage data.
 *
 * Import stays backward compatible: v1 (rules) and v2 (routes) still load
 * through the same entry point.
 */

@Serializable
data class ExportV3(
    val version: Int = 3,
    val app: String = "Shahrah",
    val appVersion: String = "",
    val exportedAt: String = "",
    val includeSecrets: Boolean = true,
    val settings: AppSettings = AppSettings(),
    val proxies: List<ProxyProfile> = emptyList(),
    val routes: List<TunnelRoute> = emptyList(),
    val globalExclusions: List<RouteEntry> = emptyList()
)

@Serializable
data class KdfParams(
    val name: String = "PBKDF2WithHmacSHA256",
    val iterations: Int = 210_000,
    val salt: String
)

@Serializable
data class CipherParams(
    val name: String = "AES/GCM/NoPadding",
    val iv: String
)

@Serializable
data class EncryptedEnvelope(
    val format: String = FORMAT,
    val version: Int = 1,
    val kdf: KdfParams,
    val cipher: CipherParams,
    val payload: String
) {
    companion object {
        const val FORMAT = "shahrah/encrypted"
    }
}

/** Result of a backup read, including what an encryption passphrase unlocked. */
data class BackupContents(
    val result: ImportResult,
    val settings: AppSettings?,
    val appVersion: String?,
    val encrypted: Boolean,
    /** True when the envelope decrypted, but passwords were stripped. */
    val secretsIncluded: Boolean
)

enum class ImportMode { REPLACE, MERGE }

/** What a merge/replace would do, shown for confirmation before applying. */
data class ImportPreview(
    val proxies: Int,
    val routes: Int,
    val globalExclusions: Int,
    val fromVersion: Int,
    val appVersion: String?,
    val hasSettings: Boolean,
    /** Items whose ids collide with existing data (merge renames them). */
    val proxyIdCollisions: List<String>,
    val routeIdCollisions: List<String>,
    val warnings: List<String>
)

object BackupCodec {

    const val CURRENT_VERSION = 3

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val random = SecureRandom()

    // ------------------------------------------------------------- export

    fun exportV3(
        settings: AppSettings,
        proxies: List<ProxyProfile>,
        routes: List<TunnelRoute>,
        globalExclusions: List<RouteEntry>,
        appVersion: String,
        includeSecrets: Boolean,
        encryptedPassphrase: String? = null,
        now: Instant = Instant.now()
    ): String {
        val body = ExportV3(
            appVersion = appVersion,
            exportedAt = now.toString(),
            includeSecrets = includeSecrets,
            settings = if (includeSecrets) settings else settings.copy(lanPassword = ""),
            proxies = if (includeSecrets) proxies else proxies.map { it.copy(password = null) },
            routes = routes,
            globalExclusions = globalExclusions
        )
        val text = json.encodeToString(ExportV3.serializer(), body)
        return if (encryptedPassphrase.isNullOrEmpty()) text else encrypt(text, encryptedPassphrase)
    }

    fun encrypt(plaintext: String, passphrase: String): String {
        val salt = ByteArray(16).also(random::nextBytes)
        val key = deriveKey(passphrase, salt, ITERATIONS)
        val iv = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        val sealed = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val env = EncryptedEnvelope(
            kdf = KdfParams(iterations = ITERATIONS, salt = b64(salt)),
            cipher = CipherParams(iv = b64(iv)),
            payload = b64(sealed)
        )
        return json.encodeToString(EncryptedEnvelope.serializer(), env)
    }

    fun decrypt(envelopeText: String, passphrase: String): String {
        val env = runCatching {
            json.decodeFromJsonElement(EncryptedEnvelope.serializer(), parseObject(envelopeText))
        }.getOrElse { throw ExportException("not a backup envelope", it) }
        if (env.format != EncryptedEnvelope.FORMAT) throw ExportException("unknown envelope format")
        val salt = runCatching { Base64.getDecoder().decode(env.kdf.salt) }
            .getOrElse { throw ExportException("bad salt", it) }
        val iv = runCatching { Base64.getDecoder().decode(env.cipher.iv) }
            .getOrElse { throw ExportException("bad iv", it) }
        val payload = runCatching { Base64.getDecoder().decode(env.payload) }
            .getOrElse { throw ExportException("bad payload", it) }
        val key = deriveKey(passphrase, salt, env.kdf.iterations.coerceIn(10_000, 2_000_000))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        return try {
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            String(cipher.doFinal(payload), Charsets.UTF_8)
        } catch (e: javax.crypto.AEADBadTagException) {
            throw ExportException("wrong passphrase", e)
        } catch (e: Exception) {
            throw ExportException("decryption failed", e)
        }
    }

    /** True when [text] is an encrypted envelope (so the UI can ask for a passphrase). */
    fun isEncrypted(text: String): Boolean {
        val obj = runCatching { parseObject(text) }.getOrNull() ?: return false
        return obj["format"]?.jsonPrimitive?.contentOrNullSafe() == EncryptedEnvelope.FORMAT
    }

    // ------------------------------------------------------------- import

    /**
     * Reads any supported backup. [passphrase] is required only for
     * encrypted files. v1/v2 carry no settings; [settings] is then null
     * and the caller keeps the current ones.
     */
    fun read(text: String, passphrase: String? = null): BackupContents {
        val encrypted = isEncrypted(text)
        val plain = if (encrypted) {
            if (passphrase.isNullOrEmpty()) throw ExportException("passphrase required")
            decrypt(text, passphrase)
        } else {
            text
        }
        val root = parseObject(plain)
        val version = runCatching { root["version"]?.jsonPrimitive?.content ?.toInt() }.getOrNull() ?: 1
        return when (version) {
            1, 2 -> {
                val result = ExportCodec.import(plain)
                BackupContents(result, settings = null, appVersion = null, encrypted = encrypted, secretsIncluded = true)
            }
            3 -> {
                val v3 = runCatching { json.decodeFromJsonElement(ExportV3.serializer(), root) }
                    .getOrElse { throw ExportException("invalid v3 payload", it) }
                val proxiesMissingPassword = !v3.includeSecrets && v3.proxies.isNotEmpty() &&
            v3.proxies.all { it.password.isNullOrEmpty() }
                val result = ImportResult(
                    proxies = v3.proxies,
                    routes = v3.routes,
                    globalExclusions = v3.globalExclusions,
                    fromVersion = 3,
                    warnings = buildList {
                        if (proxiesMissingPassword) {
                            add("backup has no proxy passwords")
                        }
                    }
                )
                BackupContents(
                    result = result,
                    settings = v3.settings,
                    appVersion = v3.appVersion.ifBlank { null },
                    encrypted = encrypted,
                    secretsIncluded = v3.includeSecrets
                )
            }
            else -> throw ExportException("unsupported version $version")
        }
    }

    fun preview(contents: BackupContents, existing: ExistingData): ImportPreview {
        val existingProxyIds = existing.proxyIds
        val existingRouteIds = existing.routeIds
        return ImportPreview(
            proxies = contents.result.proxies.size,
            routes = contents.result.routes.size,
            globalExclusions = contents.result.globalExclusions.size,
            fromVersion = contents.result.fromVersion,
            appVersion = contents.appVersion,
            hasSettings = contents.settings != null,
            proxyIdCollisions = contents.result.proxies.map { it.id }.filter { it in existingProxyIds },
            routeIdCollisions = contents.result.routes.map { it.id }.filter { it in existingRouteIds },
            warnings = contents.result.warnings
        )
    }

    data class ExistingData(val proxyIds: Set<String>, val routeIds: Set<String>)

    /**
     * Applies an import to the current data. REPLACE keeps the backup's
     * ids verbatim; MERGE keeps existing rows and gives colliding
     * imported rows new ids (`id-2`, `id-3`, …) with every reference
     * (route target/fallback, excludedRouteIds) rewritten to match.
     */
    fun plan(
        contents: BackupContents,
        existing: ExistingData,
        mode: ImportMode
    ): ImportPlan {
        val proxies = contents.result.proxies
        val routes = contents.result.routes
        if (mode == ImportMode.REPLACE) {
            return ImportPlan(
                proxies = proxies,
                routes = routes,
                globalExclusions = contents.result.globalExclusions,
                settings = contents.settings,
                progressNote = "replaced"
            )
        }
        val proxyIdMap = HashMap<String, String>()
        val usedProxy = existing.proxyIds.toMutableSet()
        val newProxies = proxies.map { p ->
            val id = uniqueId(p.id, usedProxy)
            usedProxy += id
            if (id != p.id) proxyIdMap[p.id] = id
            p.copy(id = id)
        }
        val usedRoute = existing.routeIds.toMutableSet()
        val routeIdMap = HashMap<String, String>()
        val newRoutes = routes.map { r ->
            val id = uniqueId(r.id, usedRoute)
            usedRoute += id
            if (id != r.id) routeIdMap[r.id] = id
            r
        }.map { r ->
            val mappedTarget = proxyIdMap[r.target] ?: r.target
            val mappedFallback = proxyIdMap[r.fallbackTarget] ?: r.fallbackTarget
            val mappedExcluded = r.excludedRouteIds
                .map { routeIdMap[it] ?: it }
                .filter { it != r.id }
                .toSet()
            r.copy(
                id = routeIdMap[r.id] ?: r.id,
                target = mappedTarget,
                fallbackTarget = mappedFallback,
                excludedRouteIds = mappedExcluded
            )
        }
        return ImportPlan(
            proxies = newProxies,
            routes = newRoutes,
            globalExclusions = contents.result.globalExclusions,
            settings = contents.settings,
            progressNote = "merged"
        )
    }

    data class ImportPlan(
        val proxies: List<ProxyProfile>,
        val routes: List<TunnelRoute>,
        val globalExclusions: List<RouteEntry>,
        val settings: AppSettings?,
        val progressNote: String
    )

    private fun uniqueId(base: String, used: Set<String>): String {
        if (base !in used) return base
        var n = 2
        while ("$base-$n" in used) n++
        return "$base-$n"
    }

    // ------------------------------------------------------------ helpers

    private fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, 256)
        // Deterministic: same passphrase+salt must give the same key.
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun parseObject(text: String): JsonObject =
        runCatching { json.parseToJsonElement(text).jsonObject }
            .getOrElse { throw ExportException("not a JSON object", it) }

    private fun kotlinx.serialization.json.JsonPrimitive.contentOrNullSafe(): String? =
        if (this is kotlinx.serialization.json.JsonNull) null else content

    const val ITERATIONS = 210_000

    /** Constant-time compare for anything password-shaped in tests. */
    internal fun safeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}
