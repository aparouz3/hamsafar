package hamsafar.desktop.win

/**
 * Minimal adapter round-trip used by the non-blocking CI job: it answers the
 * one question CI can answer about Wintun (*does this runner allow the driver
 * to create an adapter?*) without touching routes or DNS. It never runs in the
 * app itself.
 */
object WintunSmoke {

    fun run(): String {
        val state = WintunDevice.dllState()
        if (state.error != null) return "FAIL wintun-smoke dll=${state.dllPath} error=${state.error}"
        val lines = ArrayList<String>()
        val dev = WintunDevice.create { lines += it }
        return try {
            val v = dev.driverVersion
            // A bounded read is the honest check that the ring is live; -2
            // (nothing arrived in a second) is the expected result on a runner
            // where nothing routes traffic into a brand-new adapter.
            val n = dev.tryRead(ByteArray(65536), 1000)
            "PASS wintun-smoke driver=$v read=$n ${lines.joinToString("; ")}"
        } finally {
            runCatching { dev.close() }
        }
    }
}
