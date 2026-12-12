package hamsafar.engine.win

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteJournalTest {

    @Test
    fun recordThenRecoverUndoesInReverse() {
        val store = MemoryJournalStore()
        val journal = RouteJournal(store)
        journal.record("ROUTE", "add 0.0.0.0/1 via tunnel", "dest" to "0.0.0.0/1", "ifIndex" to "42")
        journal.record("PROXY", "set system proxy", "enable" to "false", "server" to "")

        val undone = ArrayList<String>()
        val count = journal.recover(
            undo = { entry ->
                undone.add(entry.kind)
                true
            }
        )
        assertEquals(2, count)
        assertEquals(listOf("PROXY", "ROUTE"), undone)
        assertTrue(journal.isEmpty())
        assertEquals(null, store.read())
    }

    @Test
    fun failedUndoStaysForNextRecovery() {
        val store = MemoryJournalStore()
        val journal = RouteJournal(store)
        journal.record("DNS", "set dns 100.64.0.2 on if 42", "ifIndex" to "42")
        journal.record("ROUTE", "add 128.0.0.0/1", "dest" to "128.0.0.0/1")

        val count = journal.recover(undo = { entry -> entry.kind == "ROUTE" })
        assertEquals(1, count)
        assertEquals(1, journal.snapshot().size)
        assertEquals("DNS", journal.snapshot()[0].kind)

        // A second recovery (next start) still finds the DNS entry.
        val reopened = RouteJournal(store)
        assertEquals(1, reopened.snapshot().size)
        assertEquals(1, reopened.recover(undo = { true }))
        assertTrue(reopened.isEmpty())
    }

    @Test
    fun tornJournalFileIsTreatedAsEmpty() {
        val store = MemoryJournalStore("[{\"kind\":\"ROU")
        val journal = RouteJournal(store)
        assertTrue(journal.isEmpty())
    }

    @Test
    fun undoExceptionCountsAsFailureNotCrash() {
        val journal = RouteJournal(MemoryJournalStore())
        journal.record("ROUTE", "add route")
        val count = journal.recover(undo = { throw IllegalStateException("boom") })
        assertEquals(0, count)
        assertEquals(1, journal.snapshot().size)
    }

    @Test
    fun journalSurvivesReopen() {
        val store = MemoryJournalStore()
        val first = RouteJournal(store)
        first.record("ADDRESS", "assign 100.64.0.1/24", "ifIndex" to "42", "addr" to "100.64.0.1/24")
        val second = RouteJournal(store)
        assertEquals(1, second.snapshot().size)
        assertEquals("100.64.0.1/24", second.snapshot()[0].undo["addr"])
    }
}

class SystemProxySpecTest {

    @Test
    fun mergedAddsAllProtocolsAndEnables() {
        val spec = SystemProxySpec(enable = false, server = "")
            .merged(SystemProxySpec.forListener(10808))
        assertTrue(spec.isEnabledWithServer())
        assertTrue(spec.server.contains("http=127.0.0.1:10808"))
        assertTrue(spec.server.contains("https=127.0.0.1:10808"))
        assertTrue(spec.server.contains("socks=127.0.0.1:10808"))
    }

    @Test
    fun mergedKeepsUnrelatedProtocols() {
        val spec = SystemProxySpec(enable = true, server = "ftp=10.1.1.1:21")
            .merged(mapOf("http" to "127.0.0.1:10808"))
        assertTrue(spec.server.contains("ftp=10.1.1.1:21"))
        assertTrue(spec.server.contains("http=127.0.0.1:10808"))
    }

    @Test
    fun withoutRemovesOurSchemes() {
        val spec = SystemProxySpec(true, "http=127.0.0.1:10808;https=127.0.0.1:10808;socks=127.0.0.1:10808")
            .without(setOf("http", "https", "socks"))
        assertFalse(spec.enable)
        assertEquals("", spec.server)
    }

    @Test
    fun withoutKeepsForeignEntriesEnabled() {
        val spec = SystemProxySpec(true, "http=127.0.0.1:10808;ftp=10.1.1.1:21")
            .without(setOf("http"))
        assertTrue(spec.enable)
        assertEquals("ftp=10.1.1.1:21", spec.server)
    }

    @Test
    fun parseToleratesSpacesAndEmpty() {
        assertEquals(listOf("a=1:2", "b=3:4"), SystemProxySpec.parse(" a=1:2 ; b=3:4 "))
        assertTrue(SystemProxySpec.parse("").isEmpty())
        assertTrue(SystemProxySpec.parse("garbage").isEmpty())
    }

    @Test
    fun journalRoundTrip() {
        val original = SystemProxySpec(true, "http=127.0.0.1:10808")
        val restored = SystemProxySpec.fromJournal(original.enable, original.server)
        assertEquals(original, restored)
    }
}
