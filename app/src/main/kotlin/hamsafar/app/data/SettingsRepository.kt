package hamsafar.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import hamsafar.domain.AppSettings
import hamsafar.domain.Appearance
import hamsafar.domain.DefaultRoute
import hamsafar.domain.DnsMode
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

private val Context.settingsStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/**
 * DataStore-backed settings. One [AppSettings] blob; each field has its own
 * typed key so future versions can migrate piecemeal.
 */
class SettingsRepository(private val context: Context) {

    val settings: Flow<AppSettings> = context.settingsStore.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { prefs -> prefs.toSettings() }

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        context.settingsStore.edit { prefs ->
            val next = transform(prefs.toSettings())
            prefs[Keys.DEFAULT_ROUTE] = next.defaultRoute.name
            prefs[Keys.KILL_SWITCH] = next.killSwitch
            prefs[Keys.UDP_OVER_PROXY] = next.udpOverProxy
            prefs[Keys.DNS_MODE] = next.dnsMode.name
            prefs[Keys.LAN_BYPASS] = next.lanBypass
            prefs[Keys.AUTO_PING] = next.autoPingOnList
            prefs[Keys.SORT_LATENCY] = next.sortByLatency
            prefs[Keys.LOCAL_PROXY_PORT] = next.effectiveLocalProxyPort()
            prefs[Keys.BLOCK_QUIC] = next.blockQuic
            prefs[Keys.SINKHOLE_CIDRS] = next.suspectSinkholeCidrs
            prefs[Keys.POISONED_FALLBACK] = next.poisonedDnsFallback
            prefs[Keys.LEGACY_SNI_WAIT] = next.legacySniWait
            prefs[Keys.AUTO_ISOLATE] = next.autoIsolate
            prefs[Keys.TEST_URLS] = next.testUrls
            prefs[Keys.LAN_SHARE] = next.lanShare
            prefs[Keys.LAN_PORT] = next.effectiveLanPort()
            prefs[Keys.LAN_AUTH] = next.lanAuth
            prefs[Keys.LAN_USERNAME] = next.lanUsername
            prefs[Keys.LAN_PASSWORD] = next.lanPassword
            prefs[Keys.LAN_ALLOW_PRIVATE] = next.lanAllowPrivate
            prefs[Keys.LAN_EXTRA_CIDRS] = next.lanExtraCidrs
            prefs[Keys.LAN_MAX_CONNECTIONS] = next.lanMaxConnections
            prefs[Keys.LAN_IDLE_TIMEOUT_SEC] = next.lanIdleTimeoutSec
            prefs[Keys.APPEARANCE] = next.appearance.name
        }
    }

    private fun Preferences.toSettings(): AppSettings = AppSettings(
        defaultRoute = get(Keys.DEFAULT_ROUTE)
            ?.let { runCatching { DefaultRoute.valueOf(it) }.getOrNull() }
            ?: DefaultRoute.DIRECT,
        killSwitch = get(Keys.KILL_SWITCH) ?: false,
        udpOverProxy = get(Keys.UDP_OVER_PROXY) ?: false,
        dnsMode = get(Keys.DNS_MODE)
            ?.let { runCatching { DnsMode.valueOf(it) }.getOrNull() }
            ?: DnsMode.FAKE_IP,
        lanBypass = get(Keys.LAN_BYPASS) ?: true,
        autoPingOnList = get(Keys.AUTO_PING) ?: false,
        sortByLatency = get(Keys.SORT_LATENCY) ?: false,
        localProxyPort = get(Keys.LOCAL_PROXY_PORT) ?: AppSettings.DEFAULT_LOCAL_PROXY_PORT,
        blockQuic = get(Keys.BLOCK_QUIC) ?: true,
        suspectSinkholeCidrs = get(Keys.SINKHOLE_CIDRS) ?: "10.10.34.0/24",
        poisonedDnsFallback = get(Keys.POISONED_FALLBACK) ?: true,
        legacySniWait = get(Keys.LEGACY_SNI_WAIT) ?: false,
        autoIsolate = get(Keys.AUTO_ISOLATE) ?: false,
        testUrls = get(Keys.TEST_URLS) ?: AppSettings.DEFAULT_TEST_URLS,
        lanShare = get(Keys.LAN_SHARE) ?: false,
        lanPort = get(Keys.LAN_PORT) ?: AppSettings.DEFAULT_LAN_PORT,
        lanAuth = get(Keys.LAN_AUTH) ?: true,
        lanUsername = get(Keys.LAN_USERNAME) ?: AppSettings.DEFAULT_LAN_USERNAME,
        lanPassword = get(Keys.LAN_PASSWORD) ?: "",
        lanAllowPrivate = get(Keys.LAN_ALLOW_PRIVATE) ?: true,
        lanExtraCidrs = get(Keys.LAN_EXTRA_CIDRS) ?: "",
        lanMaxConnections = get(Keys.LAN_MAX_CONNECTIONS) ?: 256,
        lanIdleTimeoutSec = get(Keys.LAN_IDLE_TIMEOUT_SEC) ?: 300,
        appearance = get(Keys.APPEARANCE)
            ?.let { runCatching { Appearance.valueOf(it) }.getOrNull() }
            ?: Appearance.SYSTEM
    )

    private object Keys {
        val DEFAULT_ROUTE = stringPreferencesKey("default_route")
        val KILL_SWITCH = booleanPreferencesKey("kill_switch")
        val UDP_OVER_PROXY = booleanPreferencesKey("udp_over_proxy")
        val DNS_MODE = stringPreferencesKey("dns_mode")
        val LAN_BYPASS = booleanPreferencesKey("lan_bypass")
        val AUTO_PING = booleanPreferencesKey("auto_ping")
        val SORT_LATENCY = booleanPreferencesKey("sort_latency")
        val LOCAL_PROXY_PORT = intPreferencesKey("local_proxy_port")
        val BLOCK_QUIC = booleanPreferencesKey("block_quic")
        val SINKHOLE_CIDRS = stringPreferencesKey("sinkhole_cidrs")
        val POISONED_FALLBACK = booleanPreferencesKey("poisoned_dns_fallback")
        val LEGACY_SNI_WAIT = booleanPreferencesKey("legacy_sni_wait")
        val AUTO_ISOLATE = booleanPreferencesKey("auto_isolate")
        val TEST_URLS = stringPreferencesKey("test_urls")
        val LAN_SHARE = booleanPreferencesKey("lan_share")
        val LAN_PORT = intPreferencesKey("lan_port")
        val LAN_AUTH = booleanPreferencesKey("lan_auth")
        val LAN_USERNAME = stringPreferencesKey("lan_username")
        val LAN_PASSWORD = stringPreferencesKey("lan_password")
        val LAN_ALLOW_PRIVATE = booleanPreferencesKey("lan_allow_private")
        val LAN_EXTRA_CIDRS = stringPreferencesKey("lan_extra_cidrs")
        val LAN_MAX_CONNECTIONS = intPreferencesKey("lan_max_connections")
        val LAN_IDLE_TIMEOUT_SEC = intPreferencesKey("lan_idle_timeout_sec")
        val APPEARANCE = stringPreferencesKey("appearance")
    }
}
