package dev.locus.core.data.remote

import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Names are durable (#808): the folder is synced after a new journal and after a save's rename, before the journal goes. */
class SyncDurabilityTest {
    @get:Rule val tmp = TemporaryFolder()

    private val file by lazy { File(tmp.root, "remote-sync/p.json") }
    private val store by lazy { SyncStore(file) }

    /** At each folder sync: the saved gen and whether the journal is there. */
    private val syncs = mutableListOf<Pair<Long?, Boolean>>()

    private val real = AtomicFiles.dirSync

    @After
    fun restore() {
        AtomicFiles.dirSync = real
    }

    private fun watch() {
        AtomicFiles.dirSync = { dir ->
            assertEquals(file.parentFile, dir)
            val gen = if (file.isFile) SyncStore.json.decodeFromString(SyncState.serializer(), file.readText()).gen else null
            syncs += gen to store.journalFile.isFile
            real(dir)
        }
    }

    @Test
    fun `a new journal's name is synced`() {
        val base = store.save(SyncState("h", "/f"))
        watch()
        store.journal(base).agreed("a", SyncState.Synced("x", 1, 1, 1, 1))
        assertEquals(listOf<Pair<Long?, Boolean>>(base.gen to true), syncs)
    }

    @Test
    fun `a save syncs the rename before the journal is deleted`() {
        val base = store.save(SyncState("h", "/f"))
        store.journal(base).agreed("a", SyncState.Synced("x", 1, 1, 1, 1))
        watch()
        val next = store.save(store.load())
        assertEquals(listOf<Pair<Long?, Boolean>>(next.gen to true), syncs, "synced with the new state in place and the journal still there")
        assertTrue(!store.journalFile.exists())
    }

    @Test
    fun `a platform that refuses to open a folder doesn't fail the save`() {
        AtomicFiles.syncDir(File(tmp.root, "missing-folder"))
        store.save(SyncState("h", "/f"))
        assertEquals("h", store.load().hostId)
    }
}
