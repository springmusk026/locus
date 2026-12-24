package dev.locus.core.data.remote

import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Edits on the phone that the file's time doesn't show: the same size, in the clock tick (up to 10 ms) of the edit that
 * was just synced. [SyncSameSecondTest] is the machine's side.
 */
class PhoneSameTickTest {
    @get:Rule val tmp = TemporaryFolder()

    private val realDirSync = AtomicFiles.dirSync

    @Before
    fun noFolderSync() {
        AtomicFiles.dirSync = {}
    }

    @After
    fun folderSync() {
        AtomicFiles.dirSync = realDirSync
    }

    private fun world() = SyncWorld(tmp.newFolder(), mapOf("a.txt" to "A1", "b.txt" to "B1"))

    /** Written with [mtime] as its time. */
    private fun SyncWorld.writeAt(path: String, text: String, mtime: Long): File = write(path, text).apply { check(setLastModified(mtime)) }

    @Test
    fun `an edit in the tick of the one just uploaded goes up at the next sync`() {
        val w = world()
        val now = System.currentTimeMillis()
        w.writeAt("a.txt", "A2", now)
        w.writeAt("new.txt", "N1", now)
        w.run()
        w.writeAt("a.txt", "A3", now)
        w.writeAt("new.txt", "N2", now)
        w.run()
        assertEquals(mapOf("a.txt" to "A3", "b.txt" to "B1", "new.txt" to "N2"), w.remote())
        assertEquals(w.remote(), w.phone())
    }

    @Test
    fun `it goes up too when a sync with nothing to do came between`() {
        val w = world()
        val now = System.currentTimeMillis()
        w.writeAt("a.txt", "A2", now)
        repeat(2) { w.run() }
        w.writeAt("a.txt", "A3", now)
        w.run()
        assertEquals("A3", w.remote()["a.txt"])
    }

    @Test
    fun `an edit in the tick of one both sides made alike goes up`() {
        val w = world()
        val now = System.currentTimeMillis()
        w.writeAt("a.txt", "A2", now)
        w.machine.put("${SyncWorld.ROOT}/a.txt", "A2")
        w.run()
        w.writeAt("a.txt", "A3", now)
        w.run()
        assertEquals("A3", w.remote()["a.txt"])
        assertEquals(emptyList(), w.conflicts)
    }

    @Test
    fun `a file written well before the sync keeps its time, so it isn't read again`() {
        val w = world()
        val old = System.currentTimeMillis() - 60_000
        w.writeAt("a.txt", "A2", old)
        w.run()
        val known = SyncStore(w.stateFile).load().files.getValue("a.txt")
        assertEquals(old, known.mtime)
        assertNotEquals(RemoteSync.REHASH, known.mtime)
    }
}
