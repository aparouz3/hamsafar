package hamsafar.app.net

import hamsafar.app.vpn.HamsafarVpnService
import hamsafar.app.vpn.TunnelLog
import hamsafar.domain.AppSettings
import hamsafar.domain.ProxyProfile
import hamsafar.domain.net.ProxySelfTest
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * App-side driver for [ProxySelfTest]: supplies `protect` (so the probe's
 * own sockets never re-enter the TUN) and a resolver for the IP-mode run,
 * then formats the per-URL, per-mode report and mirrors every result line
 * into the tunnel log so the user can paste it.
 */
object SiteTest {

    suspend fun run(
        profile: ProxyProfile,
        settings: AppSettings,
        onProgress: (String) -> Unit = {}
    ): String = withContext(Dispatchers.IO) {
        val urls = AppSettings.parseTestUrls(settings.testUrls)
            .ifEmpty { AppSettings.parseTestUrls(AppSettings.DEFAULT_TEST_URLS) }
        val protect: (Socket) -> Boolean = { s ->
            val svc = HamsafarVpnService.active
            if (svc == null) {
                true
            } else {
                runCatching {
                    s.bind(InetSocketAddress(0))
                    svc.protect(s)
                }.getOrDefault(false)
            }
        }
        val resolve: (String) -> String? = { host ->
            runCatching {
                HamsafarVpnService.active?.resolver?.resolveAddress(host)?.hostAddress
                    ?: InetAddress.getByName(host).hostAddress
            }.getOrNull()
        }

        val sb = StringBuilder()
        sb.append("Test sites: ").append(profile.name)
            .append(" (").append(profile.type.name).append(' ')
            .append(profile.host).append(':').append(profile.port).append(")\n")
        if (HamsafarVpnService.active == null) {
            sb.append("note: tunnel is off — sockets are not protected\n")
        }
        for (url in urls) {
            for (mode in ProxySelfTest.TargetMode.entries) {
                onProgress("$url (${mode.name.lowercase()})")
                val r = ProxySelfTest.run(
                    profile = profile,
                    url = url,
                    mode = mode,
                    resolve = resolve,
                    protect = protect
                )
                sb.append('\n').append(r.asLogLine(profile)).append('\n')
                r.steps.forEach { st ->
                    sb.append("  ").append(st.name)
                        .append(if (st.ok) " ok" else " FAIL")
                        .append(' ').append(st.ms).append("ms")
                    if (st.detail.isNotEmpty()) sb.append(' ').append(st.detail)
                    sb.append('\n')
                }
                sb.append("  verdict: ").append(r.verdict()).append('\n')
                TunnelLog.log(r.asLogLine(profile))
            }
        }
        sb.toString()
    }
}
