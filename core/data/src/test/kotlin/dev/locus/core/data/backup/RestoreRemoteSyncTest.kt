package dev.locus.core.data.backup

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The sync state with a linked SSH machine (`files/remote-sync`) describes the workspace it was made from, so a
 * restore that brings in a workspace takes it away, in the same all-or-nothing swap (docs/design/backup.md).
 */
class RestoreRemoteSyncTest {
    @get:Rule val tmp = TemporaryFolder()

    private class SimulatedCrash : Error("process died")

    /** Counts each rename and delete as a step; the ones in [failAt] throw an IOException, or [SimulatedCrash] when [crash]. */
    private class FaultFs(private val failAt: Set<Int> = emptySet(), private val crash: Boolean = false) : RestoreFs() {
        var steps = 0
        var commitStep = -1
        private var renameFailed = false

        private fun step() {
            steps++
            renameFailed = false
            if (steps in failAt) throw if (crash) SimulatedCrash() else IOException("injected failure at step $steps")
        }

        override fun rename(from: File, to: File) {
            try {
                step()
            } catch (e: IOException) {
                renameFailed = true
                throw e
            }
            super.rename(from, to)
            if (to.name == "COMMITTED") commitStep = steps
        }

        /** A move that failed isn't saved by the copy fallback. */
        override fun copy(from: File, to: File) {
            if (renameFailed) throw IOException("copy failed too")
            super.copy(from, to)
        }

        override fun delete(file: File) {
            step()
            super.delete(file)
        }

        override fun replace(from: File, to: File) {
            step()
            super.replace(from, to)
        }
    }

    private inner class World {
        val root: File = tmp.newFolder()
        val db = File(root, "databases/locus.db")
        val settings = File(root, "files/datastore/settings.json")
        val agentHome = File(root, "files/agent-home")
        val workspace = File(root, "files/workspace")
        val vault = File(root, "files/datastore/secrets.enc")
        val remoteSync = File(root, "files/remote-sync")

        init {
            write(db, "old db")
            write(settings, "old settings")
            write(File(workspace, "project/main.py"), "mine")
            write(File(remoteSync, "abc.json"), "old state")
        }

        fun restore(fs: RestoreFs = RestoreFs()) =
            PendingRestore(File(root, "no_backup/restore"), db, settings, agentHome, workspace, vault, remoteSync = remoteSync, fs = fs)

        fun stage(withWorkspace: Boolean) {
            val r = restore()
            write(File(r.staged, BackupArchive.DATABASE_ENTRY), "new db")
            write(File(r.staged, BackupArchive.SETTINGS_ENTRY), "new settings")
            if (withWorkspace) write(File(r.staged, "${BackupArchive.WORKSPACE}/restored.txt"), "from the backup")
            r.markReady()
        }

        /** Everything under files/ with its contents: the sync state's folder, the workspace, and any leftover of the swap. */
        fun files(): Map<String, String> = File(root, "files").walkTopDown().filter { it.isFile }
            .associate { it.relativeTo(root).path to it.readText() }
    }

    private fun write(file: File, text: String) {
        file.parentFile.mkdirs()
        file.writeText(text)
    }

    private val stateKept = "files/remote-sync/abc.json" to "old state"

    @Test
    fun `a committed restore with the workspace removes the sync state`() {
        val w = World().apply { stage(withWorkspace = true) }
        assertTrue(w.restore().apply())
        w.restore().databaseOpened()
        assertFalse(w.remoteSync.exists())
        assertFalse(File(w.remoteSync.path + PendingRestore.OLD_SUFFIX).exists())
        assertEquals("from the backup", File(w.workspace, "restored.txt").readText())
    }

    @Test
    fun `a restore without the workspace keeps the sync state`() {
        val w = World().apply { stage(withWorkspace = false) }
        assertTrue(w.restore().apply())
        assertEquals("old state", File(w.remoteSync, "abc.json").readText())
        assertEquals("mine", File(w.workspace, "project/main.py").readText())
    }

    @Test
    fun `a rolled back restore keeps the sync state, whichever step fails`() {
        val measured = World().apply { stage(true) }
        val fs = FaultFs()
        assertTrue(measured.restore(fs).apply())
        assertTrue(fs.commitStep > 0)
        for (k in 1..fs.commitStep) {
            val w = World()
            val before = w.files()
            w.stage(true)
            assertFalse(w.restore(FaultFs(setOf(k))).apply(), "step $k")
            assertEquals(before, w.files(), "step $k")
            assertEquals(stateKept.second, File(w.remoteSync, "abc.json").readText(), "step $k")
        }
    }

    @Test
    fun `a crash at any step ends with the sync state kept before the commit and gone after it`() {
        val measured = World().apply { stage(true) }
        val fs = FaultFs()
        assertTrue(measured.restore(fs).apply())
        for (k in 1..fs.steps) {
            val w = World()
            w.stage(true)
            assertFailsWith<SimulatedCrash> { w.restore(FaultFs(setOf(k), crash = true)).apply() }
            val applied = w.restore().apply()
            w.restore().apply()
            w.restore().databaseOpened()
            if (k <= fs.commitStep && !applied) {
                assertEquals("old state", File(w.remoteSync, "abc.json").readText(), "step $k")
            } else {
                assertFalse(w.remoteSync.exists(), "step $k")
                assertFalse(File(w.remoteSync.path + PendingRestore.OLD_SUFFIX).exists(), "step $k")
            }
        }
    }
}
