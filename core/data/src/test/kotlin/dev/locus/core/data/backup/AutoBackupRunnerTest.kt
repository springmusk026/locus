package dev.locus.core.data.backup

import kotlin.test.assertFalse
import dev.locus.core.datastore.AutoBackupPassword
import dev.locus.core.datastore.AutoBackupStore
import dev.locus.core.model.AutoBackupOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutoBackupRunnerTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun stop() = scope.cancel()

    private val secret = "correct horse battery staple"

    /** A folder on disk; [lost] makes it behave like a revoked SAF grant. */
    private open class DirFolder(val dir: File) : BackupFolder {
        var lost = false

        override fun names(): List<String> {
            if (lost) throw FolderLostException("revoked")
            return dir.listFiles().orEmpty().filter { it.isFile }.map { it.name }
        }

        override fun create(name: String): NewBackupFile {
            if (lost) throw FolderLostException("revoked")
            val file = File(dir, name).apply { createNewFile() }
            return object : NewBackupFile {
                override fun output(): OutputStream = file.outputStream()
                override fun discard() {
                    file.delete()
                }
            }
        }

        override fun open(name: String): java.io.InputStream = File(dir, name).inputStream()

        override fun delete(name: String) {
            File(dir, name).delete()
        }
    }

    private class FakePassword(var loaded: () -> AutoBackupPassword.Loaded) : AutoBackupPassword {
        val handedOut = mutableListOf<CharArray>()
        override fun save(password: CharArray) = Unit
        override fun load(): AutoBackupPassword.Loaded = loaded().also { if (it is AutoBackupPassword.Loaded.Present) handedOut += it.password }
        override fun clear() = Unit
    }

    private class Alerts : AutoBackupAlerts {
        val failures = mutableListOf<AutoBackupOutcome>()
        var cleared = 0
        override fun failed(outcome: AutoBackupOutcome, message: String?) {
            failures += outcome
        }
        override fun clear() {
            cleared++
        }
    }

    /** A phone's data, as in [BackupTest]: a database that passes as SQLite, settings and agent home. */
    private fun sources(): BackupSources {
        val root = tmp.newFolder("phone")
        val db = File(root, "locus.db")
        val bytes = ByteArray(4096) { (it % 251).toByte() }
        "SQLite format 3\u0000".encodeToByteArray().copyInto(bytes)
        // user_version 8, big-endian at offset 60.
        bytes[60] = 0; bytes[61] = 0; bytes[62] = 0; bytes[63] = 8
        db.writeBytes(bytes)
        val settings = File(root, "settings.json").apply { writeText("""{"customInstructions":"be brief"}""") }
        val home = File(root, "agent-home").apply { File(this, "memory").mkdirs() }
        File(home, "memory/MEMORY.md").writeText("- likes Kotlin\n")
        return BackupSources(databaseSnapshot = db, settingsFile = settings, agentHome = home, workspace = null, vault = null)
    }

    /** Whether [writer]'s backups could be checked for the saved keys. */
    private var keysRead = true

    /** What BackupManager.backup writes, with the test's iteration count. */
    private fun writer(sources: BackupSources, fail: IOException? = null) = BackupWriter { open, password ->
        val plan = BackupArchive.plan(sources)
        val manifest = BackupManifest(appVersion = "0.1.0", appVersionCode = 1, schemaVersion = 8, createdAt = 1, sections = plan.sections)
        open().use { out ->
            BackupCrypto.encrypt(out, password, iterations = 10_000).use { encrypted ->
                BackupArchive.write(encrypted, plan, manifest)
                if (fail != null) throw fail
            }
        }
        keysRead
    }

    private class Setup(val runner: AutoBackupRunner, val store: AutoBackupStore, val folder: DirFolder, val alerts: Alerts, val password: FakePassword) {
        var stopped = 0
    }

    private suspend fun setup(
        writer: BackupWriter? = null,
        keep: Int = 5,
        busy: Boolean = false,
        password: () -> AutoBackupPassword.Loaded = { AutoBackupPassword.Loaded.Present(secret.toCharArray()) },
        clock: () -> Long = { 1_767_225_600_000 },
        folder: (File) -> DirFolder = ::DirFolder,
    ): Setup {
        val store = AutoBackupStore.inFile(File(tmp.root, "auto_backup.json"), scope)
        store.update { it.copy(enabled = true, folderUri = "content://tree/backups", keep = keep) }
        val made = folder(tmp.newFolder("backups"))
        val alerts = Alerts()
        val pw = FakePassword(password)
        var setup: Setup? = null
        val runner = AutoBackupRunner(store, pw, writer ?: writer(sources()), { made }, { busy }, alerts, clock, stopSchedule = { setup!!.stopped++ })
        return Setup(runner, store, made, alerts, pw).also { setup = it }
    }

    @Test fun `writes a backup the restore code opens with the same password`() = runTest {
        val s = setup()
        assertEquals(AutoBackupRun.Done, s.runner.run())
        val file = File(s.folder.dir, "locus-auto-20260101-000000.locusbackup")
        assertTrue(file.isFile)
        val opened = BackupCrypto.open(file.inputStream())
        val key = BackupCrypto.unlock(opened, secret.toCharArray())
        val staged = tmp.newFolder("staged")
        val extracted = BackupArchive.extract(BackupCrypto.decrypt(opened, key), staged, 8, NO_DATABASE_CHECK)
        assertEquals(listOf(BackupArchive.DATABASE, BackupArchive.SETTINGS, BackupArchive.AGENT_HOME), extracted.manifest.sections.map { it.name })
        assertNull(extracted.vault)
        assertEquals("- likes Kotlin\n", File(staged, "${BackupArchive.AGENT_HOME}/memory/MEMORY.md").readText())
        val settings = s.store.current()
        assertEquals(AutoBackupOutcome.Success, settings.lastOutcome)
        assertEquals(1_767_225_600_000, settings.lastSuccessAt)
        assertEquals(emptyList(), s.alerts.failures)
        // The password handed out was wiped after use.
        assertTrue(s.password.handedOut.single().all { it == '\u0000' })
    }

    @Test fun `keeps the newest copies and leaves manual backups and other files alone`() = runTest {
        var now = 1_767_225_600_000
        val s = setup(keep = 2, clock = { now })
        File(s.folder.dir, "locus-2026-01-01.locusbackup").writeText("manual")
        File(s.folder.dir, "notes.txt").writeText("mine")
        repeat(4) {
            s.runner.run()
            now += 86_400_000
        }
        assertEquals(
            listOf("locus-2026-01-01.locusbackup", "locus-auto-20260103-000000.locusbackup", "locus-auto-20260104-000000.locusbackup", "notes.txt"),
            s.folder.dir.list()!!.sorted(),
        )
    }

    @Test fun `a lost key writes nothing, is recorded and notified, and doesn't retry`() = runTest {
        val s = setup(password = { AutoBackupPassword.Loaded.KeyLost })
        assertEquals(AutoBackupRun.Done, s.runner.run())
        assertEquals(emptyList(), s.folder.dir.list()!!.toList())
        assertEquals(AutoBackupOutcome.KeyLost, s.store.current().lastOutcome)
        assertEquals(listOf(AutoBackupOutcome.KeyLost), s.alerts.failures)
        // Stopped until the password is entered again: no daily re-notifying.
        assertEquals(1, s.stopped)
    }

    @Test fun `no saved password writes nothing`() = runTest {
        val s = setup(password = { AutoBackupPassword.Loaded.Missing })
        assertEquals(AutoBackupRun.Done, s.runner.run())
        assertEquals(emptyList(), s.folder.dir.list()!!.toList())
        assertEquals(AutoBackupOutcome.PasswordNeeded, s.store.current().lastOutcome)
        assertEquals(1, s.stopped)
    }

    @Test fun `a key store that isn't ready is retried, then reported, never as a lost key`() = runTest {
        val s = setup(password = { AutoBackupPassword.Loaded.Unavailable })
        assertEquals(AutoBackupRun.Retry, s.runner.run(attempt = 0))
        assertNull(s.store.current().lastOutcome)
        assertEquals(AutoBackupRun.Done, s.runner.run(attempt = AutoBackupRunner.MAX_ATTEMPTS - 1))
        assertEquals(AutoBackupOutcome.KeyUnavailable, s.store.current().lastOutcome)
        assertEquals(listOf(AutoBackupOutcome.KeyUnavailable), s.alerts.failures)
        assertEquals(0, s.stopped)
        assertEquals(emptyList(), s.folder.dir.list()!!.toList())
    }

    @Test fun `a backup made while the saved keys can't be read is kept, and noted until the next one`() = runTest {
        var keyLost = false
        val s = setup(password = { if (keyLost) AutoBackupPassword.Loaded.KeyLost else AutoBackupPassword.Loaded.Present(secret.toCharArray()) })
        keysRead = false
        assertEquals(AutoBackupRun.Done, s.runner.run())
        assertEquals(AutoBackupOutcome.Success, s.store.current().lastOutcome)
        assertTrue(s.store.current().lastKeysUnread)
        assertEquals(1, s.folder.names().size)
        // A run that made no backup says nothing about the one there is.
        keyLost = true
        s.runner.run()
        assertEquals(AutoBackupOutcome.KeyLost, s.store.current().lastOutcome)
        assertTrue(s.store.current().lastKeysUnread)
        keyLost = false
        keysRead = true
        s.runner.run()
        assertFalse(s.store.current().lastKeysUnread)
    }

    @Test fun `the file being written is named in the store first, and a leftover from a dead process is deleted`() = runTest {
        var seen: String? = null
        var ref: Setup? = null
        val base = writer(sources())
        val s = setup(writer = { open, pw -> seen = ref!!.store.current().writing; base.write(open, pw) }).also { ref = it }
        // A process died writing this one; a near-miss name in `writing` is never deleted.
        File(s.folder.dir, "locus-auto-20251231-000000.locusbackup").writeText("half")
        File(s.folder.dir, "locus-2025-12-31.locusbackup").writeText("manual")
        s.store.update { it.copy(writing = "locus-auto-20251231-000000.locusbackup", writingIn = it.folderUri) }
        s.runner.run()
        assertEquals("locus-auto-20260101-000000.locusbackup", seen)
        assertNull(s.store.current().writing)
        assertEquals(listOf("locus-2025-12-31.locusbackup", "locus-auto-20260101-000000.locusbackup"), s.folder.dir.list()!!.sorted())
        s.store.update { it.copy(writing = "locus-2025-12-31.locusbackup", writingIn = it.folderUri) }
        s.runner.run()
        assertTrue(File(s.folder.dir, "locus-2025-12-31.locusbackup").isFile)
        assertNull(s.store.current().writing)
    }

    @Test fun `a leftover in the folder before isn't looked for in the new one`() = runTest {
        val s = setup()
        // The same name in the new folder: a synced or copied backup, whole.
        val good = File(s.folder.dir, "locus-auto-20251231-000000.locusbackup").apply { writeText("whole") }
        s.store.update { it.copy(writing = good.name, writingIn = "content://tree/before") }
        s.runner.run()
        assertEquals("whole", good.readText())
        assertNull(s.store.current().writing)
        assertNull(s.store.current().writingIn)
        // From a version that didn't note the folder: nobody can say, so nothing is deleted.
        s.store.update { it.copy(writing = good.name, writingIn = null) }
        s.runner.run()
        assertEquals("whole", good.readText())
    }

    @Test fun `a backup that can't make its file never costs one that is there`() = runTest {
        var now = 1_767_225_600_000
        var full = false
        val s = setup(clock = { now }, folder = { dir -> object : DirFolder(dir) {
            override fun create(name: String): NewBackupFile = if (full) throw IOException("The folder is full") else super.create(name)
        } })
        s.runner.run()
        val good = File(s.folder.dir, "locus-auto-20260101-000000.locusbackup")
        val bytes = good.readBytes()
        // The same second again (a clock set back), and the file can't be made; then a retry a minute later.
        full = true
        s.runner.run()
        now += 60_000
        s.runner.run()
        assertContentEquals(bytes, good.readBytes())
        full = false
        now -= 60_000
        s.runner.run()
        assertContentEquals(bytes, good.readBytes())
        assertEquals(listOf(good.name, "locus-auto-20260101-000001.locusbackup"), s.folder.dir.list()!!.sorted())
    }

    @Test fun `a failed write clears the name once its file is deleted`() = runTest {
        val s = setup(writer = writer(sources(), fail = IOException("disk went away")))
        s.runner.run(attempt = AutoBackupRunner.MAX_ATTEMPTS - 1)
        assertNull(s.store.current().writing)
        assertEquals(emptyList(), s.folder.dir.list()!!.toList())
    }

    @Test fun `the backup just written is kept even when a wrong clock dated another one later`() = runTest {
        val s = setup(keep = 1)
        File(s.folder.dir, "locus-auto-20990101-000000.locusbackup").writeText("from a wrong clock")
        // Made by this install while its clock was wrong, so it's recorded as its own (#861).
        s.store.update { it.withRecorded(it.folderUri!!, listOf("locus-auto-20990101-000000.locusbackup")) }
        s.runner.run()
        assertEquals(listOf("locus-auto-20260101-000000.locusbackup"), s.folder.dir.list()!!.toList())
    }

    @Test fun `a second run while one is writing returns Retry and writes nothing`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val base = writer(sources())
        val s = setup(writer = { open, pw -> started.complete(Unit); gate.await(); base.write(open, pw) })
        val first = async(Dispatchers.Default) { s.runner.run() }
        started.await()
        assertEquals(AutoBackupRun.Retry, s.runner.run())
        gate.complete(Unit)
        assertEquals(AutoBackupRun.Done, first.await())
        assertEquals(listOf("locus-auto-20260101-000000.locusbackup"), s.folder.dir.list()!!.toList())
    }

    @Test fun `a folder Locus can't open any more is FolderLost, without retrying`() = runTest {
        val s = setup()
        s.folder.lost = true
        assertEquals(AutoBackupRun.Done, s.runner.run())
        assertEquals(AutoBackupOutcome.FolderLost, s.store.current().lastOutcome)
        assertEquals(listOf(AutoBackupOutcome.FolderLost), s.alerts.failures)
    }

    @Test fun `a write error deletes the partial file and retries, then reports`() = runTest {
        val s = setup(writer = writer(sources(), fail = IOException("disk went away")))
        assertEquals(AutoBackupRun.Retry, s.runner.run(attempt = 0))
        assertEquals(emptyList(), s.folder.dir.list()!!.toList())
        assertNull(s.store.current().lastOutcome)
        assertEquals(AutoBackupRun.Done, s.runner.run(attempt = AutoBackupRunner.MAX_ATTEMPTS - 1))
        assertEquals(emptyList(), s.folder.dir.list()!!.toList())
        val settings = s.store.current()
        assertEquals(AutoBackupOutcome.Failed, settings.lastOutcome)
        assertEquals("disk went away", settings.lastMessage)
        assertEquals(listOf(AutoBackupOutcome.Failed), s.alerts.failures)
    }

    @Test fun `waits while a manual backup, a restore or a run is under way`() = runTest {
        val s = setup(busy = true)
        assertEquals(AutoBackupRun.Retry, s.runner.run())
        assertEquals(emptyList(), s.folder.dir.list()!!.toList())
        assertNull(s.store.current().lastRunAt)
    }

    @Test fun `does nothing when turned off`() = runTest {
        val s = setup()
        s.store.update { it.copy(enabled = false) }
        assertEquals(AutoBackupRun.Done, s.runner.run())
        assertEquals(emptyList(), s.folder.dir.list()!!.toList())
        assertNull(s.store.current().lastRunAt)
    }

    @Test fun `a success after a failure takes the notice back`() = runTest {
        var loaded: () -> AutoBackupPassword.Loaded = { AutoBackupPassword.Loaded.KeyLost }
        val s = setup(password = { loaded() })
        s.runner.run()
        loaded = { AutoBackupPassword.Loaded.Present(secret.toCharArray()) }
        s.runner.run()
        assertEquals(1, s.alerts.cleared)
        assertNotNull(s.store.current().lastSuccessAt)
        assertContentEquals(listOf("locus-auto-20260101-000000.locusbackup"), s.folder.dir.list()!!.toList())
    }
}
