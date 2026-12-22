package dev.locus.core.data.remote

import dev.locus.core.data.remote.SyncState.Pending
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** [SyncStore]: the state plus a replay of its journal, and which journals count (#808). */
class SyncStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val file by lazy { File(tmp.root, "remote-sync/p.json") }
    private val one = SyncState.Synced("h1", 1, 2, 3, 4)
    private val two = SyncState.Synced("h2", 5, 6, 7, 8)

    private fun store() = SyncStore(file)

    private fun saved(files: Map<String, SyncState.Synced> = emptyMap()) = store().save(SyncState("host", "/f", files))

    @Test
    fun `the journal is replayed onto the state in order`() {
        val base = saved(mapOf("kept.txt" to one, "gone.txt" to one))
        store().journal(base).apply {
            intents(mapOf("a" to Pending(Pending.Kind.UPLOAD, "ha", 1, 2), "b" to Pending(Pending.Kind.PULL, "hb"), "c" to Pending(Pending.Kind.UPLOAD, "hc")), durable = true)
            agreed("a", two)
            forgotten("gone.txt")
            settled("b")
        }
        val loaded = store().load()
        assertEquals(mapOf("kept.txt" to one, "a" to two), loaded.files)
        assertEquals(setOf("c"), loaded.pending.keys)
        assertEquals(base.gen, loaded.gen)
    }

    @Test
    fun `a torn last line is ignored, and the next sync appends after the last whole one`() {
        val base = saved()
        store().journal(base).agreed("a", one)
        store().journalFile.appendText("{\"op\":\"agreed\",\"path\":\"x\"")
        assertEquals(setOf("a"), store().load().files.keys)

        val again = store()
        again.journal(again.load()).agreed("b", two)
        assertEquals(mapOf("a" to one, "b" to two), store().load().files)
    }

    @Test
    fun `a whole line without its line break is torn too`() {
        val base = saved()
        store().journal(base).agreed("a", one)
        store().journalFile.appendText(SyncStore.json.encodeToString(JournalLine.serializer(), JournalLine(JournalLine.AGREED, path = "x", synced = two)))
        assertEquals(setOf("a"), store().load().files.keys)
    }

    @Test
    fun `a journal of an older gen is ignored, as after a crash between the rename and the delete`() {
        val base = saved()
        store().journal(base).agreed("a", one)
        val journal = store().journalFile.readBytes()
        val next = store().save(base)
        store().journalFile.writeBytes(journal)
        val loaded = store().load()
        assertEquals(emptyMap(), loaded.files)
        assertEquals(base.gen + 1, next.gen)
        assertEquals(next.gen, loaded.gen)
    }

    @Test
    fun `a journal for another machine or folder is ignored`() {
        val base = saved()
        store().journal(base.copy(hostId = "other")).agreed("a", one)
        assertEquals(emptyMap(), store().load().files)
        store().journalFile.delete()
        store().journal(base.copy(folder = "/elsewhere")).agreed("a", one)
        assertEquals(emptyMap(), store().load().files)
    }

    @Test
    fun `with no state file yet, a journal for gen 0 is replayed for its machine and folder`() {
        store().journal(SyncState("host", "/f")).agreed("a", one)
        val loaded = store().load()
        assertEquals(SyncState("host", "/f", mapOf("a" to one)), loaded)
        assertEquals(1, store().save(loaded).gen)
    }

    @Test
    fun `a corrupt state file reads as no state, and the next save replaces it`() {
        file.parentFile.mkdirs()
        file.writeText("{not json")
        assertEquals(SyncState(), store().load())
        store().save(SyncState("host", "/f", mapOf("a" to one)))
        assertEquals(mapOf("a" to one), store().load().files)
    }

    @Test
    fun `a save compacts, writing the whole state, and the gen goes up and the journal goes`() {
        val base = saved(mapOf("kept.txt" to one))
        store().journal(base).agreed("a", two)
        val next = store().save(store().load())
        assertFalse(store().journalFile.exists())
        assertFalse(File(file.path + ".tmp").exists())
        assertEquals(base.gen + 1, next.gen)
        assertEquals(mapOf("kept.txt" to one, "a" to two), SyncStore.json.decodeFromString(SyncState.serializer(), file.readText()).files)
        assertEquals(next, store().load())
    }

    @Test
    fun `a state file from before #808 reads as gen 0 with nothing pending, and takes a journal`() {
        file.parentFile.mkdirs()
        file.writeText("""{"hostId":"host","folder":"/f","files":{"a":{"hash":"h1","size":1,"mtime":2,"remoteSize":3,"remoteMtime":4}}}""")
        val old = store().load()
        assertEquals(SyncState("host", "/f", mapOf("a" to one), gen = 0, pending = emptyMap()), old)
        store().journal(old).agreed("b", two)
        assertEquals(mapOf("a" to one, "b" to two), store().load().files)
        assertEquals(1, store().save(store().load()).gen)
    }
}
