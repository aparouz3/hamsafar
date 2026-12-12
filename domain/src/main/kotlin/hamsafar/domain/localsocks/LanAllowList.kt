package hamsafar.domain.localsocks

import hamsafar.domain.Cidr
import hamsafar.domain.Sinkhole
import java.security.SecureRandom

/**
 * Source allow-list for the LAN-sharing listener (v0.7.16).
 *
 * The listener binds 0.0.0.0 so hotspot and Wi-Fi clients can reach it;
 * which sources are *accepted* is decided here, per connection:
 *  - RFC1918 / link-local / CGNAT sources (the hotspot subnet the phone
 *    itself hands out shows up as one of these — usually 192.168.x.x),
 *  - any extra CIDRs the user typed in settings.
 * With [allowPrivate] off only the extra ranges count (any source the
 * listener can reach is otherwise accepted).
 *
 * Hard rules are applied separately by the server and cannot be disabled:
 * loopback (127.0.0.0/8) and the phone's own interface addresses never
 * reach this check — they are refused earlier.
 */
class LanAllowList(
    private val allowPrivate: Boolean,
    extraCidrs: List<String>
) {
    private val extra: List<Cidr> = extraCidrs.mapNotNull { Cidr.parse(it) }

    fun allows(ip: String): Boolean {
        if (extra.any { it.contains(ip) }) return true
        if (!allowPrivate) return true
        return Sinkhole.isPrivateOrBogon(ip)
    }

    companion object {
        /**
         * Random 16-char password (letters+digits), generated when the user
         * first turns LAN sharing on. SecureRandom: the password is the only
         * thing standing between a LAN client and the user's proxies.
         */
        fun generatePassword(random: SecureRandom = SecureRandom()): String {
            val alphabet = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
            return buildString(16) {
                repeat(16) { append(alphabet[random.nextInt(alphabet.length)]) }
            }
        }
    }
}
