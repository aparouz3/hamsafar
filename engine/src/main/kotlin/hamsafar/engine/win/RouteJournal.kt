package hamsafar.engine.win

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Un-do journal for every system change the Windows app makes.
 *
 * The rule of the stage: the machine must never be left without working DNS
 * or routes, even after a crash or a power cut. Each step is written and
 * flushed BEFORE the change is applied, so recovery at next start can always
 * undo it. [Recovery] replays the undo actions in reverse order.
 *
 * Pure JSON + a [JournalStore] interface; the file lives in
 * %LOCALAPPDATA%\Shahrah\journal.json on Windows, tests use memory.
 */
@Serializable
data class JournalEntry(
    /** ROUTE, ADDRESS, DNS, PROXY or KILL_SWITCH. */
    val kind: String,
    /** Human line for the connect log. */
    val description: String,
    /** Values needed to undo, kind-specific, already JSON-friendly. */
    val undo: Map<String, String> = emptyMap(),
    val atMs: Long = System.currentTimeMillis()
)

interface JournalStore {
    fun read(): String?
    fun write(text: String)
    fun clear()
}

/** In-memory store for tests and for a journal-less session. */
class MemoryJournalStore(private var text: String? = null) : JournalStore {
    override fun read(): String? = text
    override fun write(text: String) {
        this.text = text
    }

    override fun clear() {
        text = null
    }
}

class RouteJournal(private val store: JournalStore) {

    private val json = Json { prettyPrint = true }
    private val entries = ArrayList<JournalEntry>()

    init {
        load()
    }

    fun isEmpty(): Boolean = entries.isEmpty()

    val size: Int get() = entries.size

    fun snapshot(): List<JournalEntry> = entries.toList()

    /** Persist-first, then the caller applies the change. */
    fun record(entry: JournalEntry) {
        entries.add(entry)
        persist()
    }

    fun record(kind: String, description: String, vararg undo: Pair<String, String>) {
        record(JournalEntry(kind = kind, description = description, undo = mapOf(*undo)))
    }

    /**
     * Undo actions in reverse order via [undo], logging each. Entries whose
     * undo fails stay in the journal so the next recovery retries them.
     */
    fun recover(undo: (JournalEntry) -> Boolean, log: (String) -> Unit = {}): Int {
        var done = 0
        val remaining = ArrayList<JournalEntry>()
        for (entry in entries.asReversed()) {
            val ok = try {
                undo(entry)
            } catch (e: Exception) {
                log("journal-undo-fail kind=${entry.kind} err=${e.message}")
                false
            }
            if (ok) {
                done++
                log("journal-undone kind=${entry.kind} ${entry.description}")
            } else {
                remaining.add(entry)
            }
        }
        entries.clear()
        entries.addAll(remaining.asReversed())
        persist()
        return done
    }

    fun clear() {
        entries.clear()
        store.clear()
    }

    private fun load() {
        val text = store.read() ?: return
        val parsed = try {
            json.decodeFromString<List<JournalEntry>>(text)
        } catch (_: Exception) {
            // A torn write is the normal crash case: keep nothing and let the
            // caller run the blunt-force repair (system proxy reset, route
            // cleanup by adapter name).
            emptyList()
        }
        entries.addAll(parsed)
    }

    private fun persist() {
        if (entries.isEmpty()) {
            store.clear()
        } else {
            store.write(json.encodeToString(kotlinx.serialization.builtins.ListSerializer(JournalEntry.serializer()), entries))
        }
    }
}
