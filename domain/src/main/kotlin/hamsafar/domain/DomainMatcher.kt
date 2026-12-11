package hamsafar.domain

/**
 * Domain-pattern matcher. Patterns are lowercased and stripped of the
 * trailing root dot before comparison.
 *
 * Accepted forms:
 *  - "example.com"     exact match only
 *  - "*.example.com"   any subdomain (a.example.com, b.a.example.com) but NOT the apex
 *  - ".example.com"    the apex AND any subdomain (convenience form)
 *
 * Anything else (bare "*", embedded wildcards) is treated as an exact
 * literal; the entry validator flags it so the UI can refuse to save it.
 */
object DomainMatcher {

    fun normalize(domain: String): String = domain.trim().trimEnd('.').lowercase()

    fun matches(domain: String, pattern: String): Boolean {
        val d = normalize(domain)
        val p = normalize(pattern)
        if (d.isEmpty() || p.isEmpty()) return false
        return when {
            p.startsWith("*.") -> {
                val suffix = p.substring(1) // ".example.com"
                d.length > suffix.length && d.endsWith(suffix)
            }
            p.startsWith(".") -> d == p.substring(1) || d.endsWith(p)
            else -> d == p
        }
    }

    /** True when the pattern is one of the supported forms. */
    fun isValidPattern(pattern: String): Boolean {
        val p = normalize(pattern)
        if (p.isEmpty() || p.contains(' ') || p.startsWith("*.").not() && p.contains('*')) return false
        if (p.startsWith("*.")) {
            val rest = p.substring(2)
            return rest.isNotEmpty() && !rest.contains('*')
        }
        if (p.startsWith(".")) return p.length > 1 && !p.substring(1).contains('*')
        return true
    }
}
