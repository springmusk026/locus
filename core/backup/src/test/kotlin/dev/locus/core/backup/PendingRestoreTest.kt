package dev.locus.core.backup

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.dataStoreFile
import dev.locus.core.data.restore.RestoreFiles
import dev.locus.core.database.DatabaseBackup
import dev.locus.core.datastore.DataStoreFiles
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [PendingRestore.forApp] as `LocusApplication.attachBaseContext` calls it, and [PendingRestore.apply] on those paths. */
class PendingRestoreTest {
    @get:Rule val tmp = TemporaryFolder()

    /**
     * A context that answers for its own directories like the base context the system hands to
     * `attachBaseContext`. [app] is what `applicationContext` returns: null before the Application
     * is attached, the Application itself (whose `applicationContext` is itself) afterwards.
     */
    private class DirsContext(private val root: File, private val attached: Boolean) : ContextWrapper(null) {
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, "databases/$name")
        override fun getApplicationContext(): Context? = if (attached) this else null
    }

    @Test
    fun `forApp works before applicationContext exists`() {
        val root = tmp.newFolder()
        val base = DirsContext(root, attached = false)
        // The bug: androidx's dataStoreFile goes through applicationContext, which is null here.
        assertFailsWith<NullPointerException> { base.dataStoreFile(DataStoreFiles.SETTINGS) }

        val restore = PendingRestore.forApp(base)

        // The same file DataStoreModule opens once the app is up: dataStoreFile on the application context.
        val app = DirsContext(root, attached = true)
        assertEquals(app.dataStoreFile("settings.json"), restore.settings)
        assertEquals(File(root, "files/datastore/settings.json"), restore.settings)
        assertEquals(app.getDatabasePath(DatabaseBackup.NAME), restore.database)
        assertEquals(File(root, "files/agent-home"), restore.agentHome)
        assertEquals(File(root, "files/workspace"), restore.workspace)
        assertEquals(File(root, "no_backup/restore"), restore.root)
        assertEquals(File(root, "no_backup/${RestoreFiles.STAGED_DELETES_FILE}"), restore.stagedDeletes)
    }

    @Test
    fun `a restored database takes the chat list's staged deletes away with the old one`() {
        val root = tmp.newFolder()
        val app = DirsContext(root, attached = true)
        app.getDatabasePath(DatabaseBackup.NAME).apply { parentFile.mkdirs(); writeText("old db") }
        // A delete of a chat the backup brings back, still in its undo window when Locus was closed (#748).
        val staged = File(app.noBackupFilesDir, RestoreFiles.STAGED_DELETES_FILE).apply { writeText("chat-1") }
        val before = PendingRestore.forApp(app)
        stage(before.staged)
        before.markReady()

        val restore = PendingRestore.forApp(DirsContext(root, attached = false))
        assertTrue(restore.apply())

        assertFalse(staged.exists(), "the next start must not delete the restored chat")
        assertTrue(File(staged.path + PendingRestore.OLD_SUFFIX).exists(), "kept for a rollback until the restored database opens")
        restore.databaseOpened()
        assertFalse(staged.exists())
        assertFalse(File(staged.path + PendingRestore.OLD_SUFFIX).exists())
    }

    @Test
    fun `a restored database's run chats are checked anew, and a rollback brings the old note back`() = runTest {
        val root = tmp.newFolder()
        val app = DirsContext(root, attached = true)
        app.getDatabasePath(DatabaseBackup.NAME).apply { parentFile.mkdirs(); writeText("old db") }
        val note = dev.locus.core.data.tasks.RunChatsChecked(app).also { it.markDone() }
        assertTrue(note.done())
        val before = PendingRestore.forApp(app)
        stage(before.staged)
        before.markReady()

        val restore = PendingRestore.forApp(DirsContext(root, attached = false))
        assertTrue(restore.apply())
        assertFalse(dev.locus.core.data.tasks.RunChatsChecked(app).done(), "the backup's database wasn't checked")

        assertFalse(restore.confirmDatabase(pause = {}) { error("can't open") })
        assertFalse(PendingRestore.forApp(DirsContext(root, attached = false)).apply())
        assertTrue(dev.locus.core.data.tasks.RunChatsChecked(app).done(), "the old database was")
    }

    @Test
    fun `a rolled back restore puts the staged deletes back`() {
        val root = tmp.newFolder()
        val app = DirsContext(root, attached = true)
        val db = app.getDatabasePath(DatabaseBackup.NAME).apply { parentFile.mkdirs(); writeText("old db") }
        val staged = File(app.noBackupFilesDir, RestoreFiles.STAGED_DELETES_FILE).apply { writeText("chat-1") }
        val before = PendingRestore.forApp(app)
        stage(before.staged)
        before.markReady()
        val fails = object : RestoreFs() {
            override fun rename(from: File, to: File) {
                // The staged database can't move in, after everything was moved aside: it all goes back.
                if (from == File(before.staged, BackupArchive.DATABASE_ENTRY)) {
                    assertTrue(File(staged.path + PendingRestore.OLD_SUFFIX).exists(), "moved aside with the database")
                    throw java.io.IOException("injected")
                }
                super.rename(from, to)
            }

            override fun copy(from: File, to: File) = throw java.io.IOException("injected")
        }
        val real = PendingRestore.forApp(DirsContext(root, attached = false))
        val restore = PendingRestore(real.root, real.database, real.settings, real.agentHome, real.workspace, real.vault,
            remoteSync = real.remoteSync, stagedDeletes = real.stagedDeletes, fs = fails)

        assertFalse(restore.apply())

        assertEquals("old db", db.readText())
        assertEquals("chat-1", staged.readText(), "the old database's deletes are its own again")
    }

    @Test
    fun `staged deletes made on the restored database go when it is rolled back, and the old ones wait for the old database`() = runTest {
        val root = tmp.newFolder()
        val app = DirsContext(root, attached = true)
        val db = app.getDatabasePath(DatabaseBackup.NAME).apply { parentFile.mkdirs(); writeText("old db") }
        val staged = File(app.noBackupFilesDir, RestoreFiles.STAGED_DELETES_FILE).apply { writeText("chat-1") }
        val before = PendingRestore.forApp(app)
        stage(before.staged)
        before.markReady()
        val stuck = object : RestoreFs() {
            override fun replace(from: File, to: File) = throw java.io.IOException("injected")
        }
        val real = PendingRestore.forApp(DirsContext(root, attached = false))
        val rollsBackBadly = PendingRestore(real.root, real.database, real.settings, real.agentHome, real.workspace, real.vault,
            remoteSync = real.remoteSync, stagedDeletes = real.stagedDeletes, fs = stuck)
        assertTrue(real.apply())
        assertFalse(staged.exists(), "the old database's deletes went aside with it")
        assertFalse(real.confirmDatabase(pause = {}) { error("can't open") })

        // The old database can't come back at this start: its deletes must not return beside the backup's.
        assertFalse(rollsBackBadly.apply())
        assertTrue(db.readText() != "old db")
        assertFalse(staged.exists(), "they would delete a chat the backup brought back")

        staged.writeText("chat-of-the-backup")
        assertFalse(PendingRestore.forApp(DirsContext(root, attached = false)).apply())
        assertEquals("old db", db.readText())
        assertEquals("chat-1", staged.readText(), "each database's own deletes")
    }

    @Test
    fun `a confirmed stage is swapped in at the real paths`() {
        val root = tmp.newFolder()
        val app = DirsContext(root, attached = true)
        // What the app has now.
        val db = app.getDatabasePath(DatabaseBackup.NAME).apply { parentFile.mkdirs(); writeText("old db") }
        File(db.path + "-wal").writeText("old wal")
        File(db.path + "-shm").writeText("old shm")
        app.dataStoreFile("settings.json").apply { parentFile.mkdirs(); writeText("old settings") }
        File(app.filesDir, "agent-home/memory").mkdirs()
        File(app.filesDir, "agent-home/memory/old.md").writeText("old")
        File(app.filesDir, "workspace").mkdirs()
        File(app.filesDir, "workspace/keep.txt").writeText("mine")

        // A verified backup, staged and confirmed by the previous process (no workspace in it).
        val before = PendingRestore.forApp(app)
        stage(before.staged)
        before.markReady()

        // The next process: applied from attachBaseContext.
        assertTrue(PendingRestore.forApp(DirsContext(root, attached = false)).apply())
        // Room opened the restored database: only then do the previous files go (#744).
        PendingRestore.forApp(app).databaseOpened()

        assertEquals("new db", db.readText())
        assertFalse(File(db.path + "-wal").exists())
        assertFalse(File(db.path + "-shm").exists())
        assertEquals("new settings", app.dataStoreFile("settings.json").readText())
        assertEquals("new", File(app.filesDir, "agent-home/memory/new.md").readText())
        assertFalse(File(app.filesDir, "agent-home/memory/old.md").exists())
        assertEquals("mine", File(app.filesDir, "workspace/keep.txt").readText())
        assertFalse(File(root, "no_backup/restore").exists())
        assertTrue(root.walkTopDown().none { it.name.endsWith(".restore-old") })
        // Nothing left to apply on the start after that.
        assertFalse(PendingRestore.forApp(DirsContext(root, attached = false)).apply())
    }

    @Test
    fun `a READY stage from 0_1_2 or 0_1_3 is discarded, not applied`() {
        val root = tmp.newFolder()
        val app = DirsContext(root, attached = true)
        val settings = app.dataStoreFile("settings.json").apply { parentFile.mkdirs(); writeText("current") }
        val restore = PendingRestore.forApp(app)
        stage(restore.staged)
        File(restore.root, "READY").writeText("1761900000000")

        assertFalse(PendingRestore.forApp(DirsContext(root, attached = false)).apply())
        assertEquals("current", settings.readText())
        assertFalse(restore.root.exists())
    }

    @Test
    fun `a link Linux left in the old workspace doesn't delete the restored database`() {
        val root = tmp.newFolder()
        val app = DirsContext(root, attached = true)
        val db = app.getDatabasePath(DatabaseBackup.NAME).apply { parentFile.mkdirs(); writeText("old db") }
        // `ln -s /data/data/dev.locus/databases /workspace/evil` inside Linux.
        File(app.filesDir, "workspace").mkdirs()
        java.nio.file.Files.createSymbolicLink(File(app.filesDir, "workspace/evil").toPath(), db.parentFile.toPath())

        val before = PendingRestore.forApp(app)
        stage(before.staged)
        File(before.staged, "${BackupArchive.WORKSPACE}/restored.txt").apply { parentFile.mkdirs(); writeText("from backup") }
        before.markReady()

        assertTrue(PendingRestore.forApp(DirsContext(root, attached = false)).apply())
        PendingRestore.forApp(app).databaseOpened()

        // The old workspace (with its link) was deleted; the database the restore put in place wasn't.
        assertEquals("new db", db.readText())
        assertEquals("from backup", File(app.filesDir, "workspace/restored.txt").readText())
        assertFalse(java.nio.file.Files.exists(File(app.filesDir, "workspace/evil").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }

    private fun stage(staged: File) {
        File(staged, BackupArchive.DATABASE_ENTRY).apply { parentFile.mkdirs(); writeText("new db") }
        File(staged, BackupArchive.SETTINGS_ENTRY).apply { parentFile.mkdirs(); writeText("new settings") }
        File(staged, "${BackupArchive.AGENT_HOME}/memory").mkdirs()
        File(staged, "${BackupArchive.AGENT_HOME}/memory/new.md").writeText("new")
    }
}
