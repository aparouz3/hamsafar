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
            // Send direction: hand the driver one crafted IPv4 ICMP echo
            // request and report whether the ring accepted it. It is addressed
            // to the tunnel host address in the documented candidate /24, so a
            // runner that answers stamps the reply as a second read.
            val sendError = runCatching { dev.write(icmpEcho(), 0, 28) }.exceptionOrNull()
            val sent = if (sendError == null) 28 else -1
            val back = if (sent > 0) dev.tryRead(ByteArray(65536), 1000) else -2
            val sendNote = sendError?.let { " error=${it.javaClass.simpleName}:${it.message}" } ?: ""
            "PASS wintun-smoke driver=$v read=$n send=$sent$sendNote reply=$back ${lines.joinToString("; ")}"
        } finally {
            runCatching { dev.close() }
        }
    }

    /** 20-byte IPv4 header + 8-byte ICMP echo, checksums filled in. */
    private fun icmpEcho(): ByteArray {
        val p = ByteArray(28)
        p[0] = 0x45
        p[2] = 0
        p[3] = 28
        p[8] = 64 // TTL
        p[9] = 1 // ICMP
        // src 203.0.113.2, dst 203.0.113.1
        p[12] = 203.toByte(); p[13] = 0; p[14] = 113; p[15] = 2
        p[16] = 203.toByte(); p[17] = 0; p[18] = 113; p[19] = 1
        checksum(p, 0, 20, 10)
        p[20] = 8 // echo request
        p[24] = 0x51; p[25] = 0x41; p[26] = 0x52; p[27] = 0x54
        checksum(p, 20, 8, 2)
        return p
    }

    /** Checksum field sits [sumOffset] bytes into the header being summed. */
    private fun checksum(p: ByteArray, off: Int, len: Int, sumOffset: Int) {
        var sum = 0
        var i = off
        while (i < off + len) {
            sum += ((p[i].toInt() and 0xff) shl 8) or (p[i + 1].toInt() and 0xff)
            i += 2
        }
        while (sum shr 16 != 0) sum = (sum and 0xffff) + (sum shr 16)
        val c = sum.inv() and 0xffff
        p[off + sumOffset] = (c shr 8).toByte()
        p[off + sumOffset + 1] = c.toByte()
    }
}
