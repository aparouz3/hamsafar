package hamsafar.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainMatcherTest {

    @Test
    fun exactMatch() {
        assertTrue(DomainMatcher.matches("example.com", "example.com"))
        assertFalse(DomainMatcher.matches("sub.example.com", "example.com"))
        assertFalse(DomainMatcher.matches("example.com.evil.net", "example.com"))
    }

    @Test
    fun caseAndTrailingDotInsensitive() {
        assertTrue(DomainMatcher.matches("Example.COM.", "example.com"))
        assertTrue(DomainMatcher.matches("example.com", "EXAMPLE.com."))
    }

    @Test
    fun wildcardSubdomainsOnly() {
        assertTrue(DomainMatcher.matches("www.example.com", "*.example.com"))
        assertTrue(DomainMatcher.matches("a.b.example.com", "*.example.com"))
        assertFalse(DomainMatcher.matches("example.com", "*.example.com"))
        assertFalse(DomainMatcher.matches("notexample.com", "*.example.com"))
        assertFalse(DomainMatcher.matches("example.com.evil.net", "*.example.com"))
    }

    @Test
    fun suffixFormCoversApex() {
        assertTrue(DomainMatcher.matches("example.com", ".example.com"))
        assertTrue(DomainMatcher.matches("www.example.com", ".example.com"))
        assertFalse(DomainMatcher.matches("badexample.com", ".example.com"))
    }

    @Test
    fun patternValidation() {
        assertTrue(DomainMatcher.isValidPattern("example.com"))
        assertTrue(DomainMatcher.isValidPattern("*.example.com"))
        assertTrue(DomainMatcher.isValidPattern(".example.com"))
        assertFalse(DomainMatcher.isValidPattern("*"))
        assertFalse(DomainMatcher.isValidPattern("foo*bar.com"))
        assertFalse(DomainMatcher.isValidPattern("*.foo*bar.com"))
        assertFalse(DomainMatcher.isValidPattern(""))
        assertFalse(DomainMatcher.isValidPattern("has space.com"))
    }
}
