package dev.locus.core.data.backup

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A backup finished, but Locus was killed before it cleared its note (#861): the next run reads the noted file to
 * its end first. Whole is kept and counted, broken is deleted, and doubt leaves it, never stopping the new backup.
 */
class AutoBackupUnfinishedTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun stop() = scope.cancel()

    private val noted = autoBackupName(JAN_1 - DAY)
    private val made = autoBackupName(JAN_1)

    private suspend fun noting(bytes: ByteArray, keep: Int = 5, check: UnfinishedBackupCheck = UnfinishedBackupCheck(), checking: Boolean = false): Pair<Install, DiskFolder> {
        val folder = DiskFolder(tmp.newFolder())
        folder.file(noted).writeBytes(bytes)
        val install = Install.make(tmp, scope, { folder }, keep = keep, check = check)
        install.store.update { it.copy(writing = noted, writingIn = FOLDER_URI, checking = if (checking) noted else null) }
        return install to folder
    }

    private suspend fun Install.assertNoteCleared() {
        val s = store.current()
        assertNull(s.writing)
        assertNull(s.writingIn)
        assertNull(s.checking)
    }

    @Test fun `a finished backup is kept, recorded and counted`() = runTest {
        val bytes = wholeBackup(phoneSources(tmp))
        val (install, folder) = noting(bytes, keep = 2)
        install.runner.run()
        assertEquals(listOf(noted, made), folder.list())
        assertContentEquals(bytes, folder.file(noted).readBytes())
        assertEquals(listOf(noted, made), install.store.current().recorded[FOLDER_URI])
        install.assertNoteCleared()
        // It counts among the kept: the next backup deletes it as the oldest.
        install.now += DAY
        install.runner.run()
        assertEquals(listOf(made, autoBackupName(JAN_1 + DAY)), folder.list())
    }

    @Test fun `a cut-off, header-only or empty file is deleted`() = runTest {
        val whole = wholeBackup(phoneSources(tmp))
        val header = BackupCrypto.open(whole.inputStream()).let { whole.size - it.rest.readBytes().size }
        for (bytes in listOf(whole.copyOf(whole.size / 2), whole.copyOf(whole.size - 1), whole.copyOf(header), ByteArray(0), "half".toByteArray())) {
            val (install, folder) = noting(bytes)
            install.runner.run()
            assertEquals(listOf(made), folder.list(), "${bytes.size} bytes")
            assertEquals(listOf(made), install.store.current().recorded[FOLDER_URI])
            install.assertNoteCleared()
        }
    }

    @Test fun `a folder that won't delete a broken file doesn't stop the backups`() = runTest {
        val (install, folder) = noting("half".toByteArray())
        folder.failDelete = { it == noted }
        assertEquals(AutoBackupRun.Done, install.runner.run())
        assertEquals(listOf(noted, made), folder.list())
        assertEquals(listOf(made), install.store.current().recorded[FOLDER_URI])
        install.assertNoteCleared()
    }

    @Test fun `a backup that failed part-way is deleted though its encryption was closed cleanly`() = runTest {
        // What BackupManager leaves when it is cancelled: closing the encryption authenticates what was written so far.
        val plan = BackupArchive.plan(phoneSources(tmp))
        val manifest = BackupManifest(appVersion = "0.1.0", appVersionCode = 1, schemaVersion = 8, createdAt = 1, sections = plan.sections)
        val out = java.io.ByteArrayOutputStream()
        val failed = runCatching {
            BackupCrypto.encrypt(out, TEST_SECRET.toCharArray(), iterations = BackupCrypto.MIN_ITERATIONS).use { encrypted ->
                BackupArchive.write(encrypted, plan, manifest) { throw IOException("stopped") }
            }
        }
        assertTrue(failed.isFailure)
        val (install, folder) = noting(out.toByteArray())
        install.runner.run()
        assertEquals(listOf(made), folder.list())
        assertEquals(listOf(made), install.store.current().recorded[FOLDER_URI])
    }

    @Test fun `a provider that gives fewer bytes than it says the file has leaves it`() = runTest {
        val whole = wholeBackup(phoneSources(tmp))
        val (install, folder) = noting(whole.copyOf(whole.size / 2))
        folder.sizes = { whole.size.toLong() }
        install.runner.run()
        assertEquals(listOf(noted, made), folder.list())
        assertEquals(listOf(made), install.store.current().recorded[FOLDER_URI])
        install.assertNoteCleared()
    }

    @Test fun `a provider that blocks doesn't hold up this backup or the next`() = runTest {
        val release = java.util.concurrent.CountDownLatch(1)
        val (install, folder) = noting(wholeBackup(phoneSources(tmp)), check = UnfinishedBackupCheck(limitMillis = 200))
        folder.onOpen = { release.await() }
        try {
            assertEquals(AutoBackupRun.Done, install.runner.run())
            assertEquals(listOf(noted, made), folder.list())
            install.assertNoteCleared()
            install.now += DAY
            assertEquals(AutoBackupRun.Done, install.runner.run())
            assertEquals(listOf(noted, made, autoBackupName(JAN_1 + DAY)), folder.list())
        } finally {
            release.countDown()
        }
    }

    @Test fun `a file made with another password is left, not recorded, and the backup is made`() = runTest {
        val (install, folder) = noting(wholeBackup(phoneSources(tmp), password = "an earlier password"))
        install.runner.run()
        assertEquals(listOf(noted, made), folder.list())
        assertEquals(listOf(made), install.store.current().recorded[FOLDER_URI])
        install.assertNoteCleared()
    }

    @Test fun `a provider error while opening or reading leaves the file`() = runTest {
        val whole = wholeBackup(phoneSources(tmp))
        val cases = listOf<(DiskFolder) -> Unit>(
            { it.failOpen = IOException("The provider is offline") },
            // Part-way through the encrypted part, and inside the header, where BackupCrypto wraps it.
            { it.failReadAfter = whole.size / 2L },
            { it.failReadAfter = 10L },
        )
        for (fail in cases) {
            val (install, folder) = noting(whole)
            fail(folder)
            install.runner.run()
            assertEquals(listOf(noted), folder.opened)
            assertEquals(listOf(noted, made), folder.list())
            assertEquals(listOf(made), install.store.current().recorded[FOLDER_URI])
            install.assertNoteCleared()
        }
    }

    @Test fun `a check past its time limit leaves the file`() = runTest {
        // Every look at the clock is three minutes later: the first chunk already runs past two minutes.
        var t = 0L
        val slow = UnfinishedBackupCheck(elapsed = { t.also { t += 180_000 } })
        val (install, folder) = noting(wholeBackup(phoneSources(tmp)), check = slow)
        install.runner.run()
        assertEquals(listOf(noted, made), folder.list())
        assertEquals(listOf(made), install.store.current().recorded[FOLDER_URI])
        install.assertNoteCleared()
    }

    @Test fun `a check an earlier run began and never ended is given up, and the backup is made`() = runTest {
        // Broken, so a check would delete it: the mark says a check already hung on it, so it isn't opened again.
        val (install, folder) = noting("half".toByteArray(), checking = true)
        assertEquals(AutoBackupRun.Done, install.runner.run())
        assertTrue(folder.opened.isEmpty())
        assertEquals(listOf(noted, made), folder.list())
        assertEquals(listOf(made), install.store.current().recorded[FOLDER_URI])
        install.assertNoteCleared()
    }

    @Test fun `the check is noted before the file is opened`() = runTest {
        val folder = DiskFolder(tmp.newFolder())
        folder.file(noted).writeBytes(wholeBackup(phoneSources(tmp)))
        lateinit var install: Install
        var seen: String? = "not opened"
        val watching = object : BackupFolder by folder {
            override fun open(name: String) = kotlinx.coroutines.runBlocking { install.store.current().checking }.let { seen = it; folder.open(name) }
        }
        install = Install.make(tmp, scope, { watching }, keep = 5)
        install.store.update { it.copy(writing = noted, writingIn = FOLDER_URI) }
        install.runner.run()
        assertEquals(noted, seen)
        install.assertNoteCleared()
    }

    @Test fun `a noted file that is gone just clears the note`() = runTest {
        val (install, folder) = noting(ByteArray(0))
        folder.file(noted).delete()
        install.runner.run()
        assertTrue(folder.opened.isEmpty())
        assertEquals(listOf(made), folder.list())
        install.assertNoteCleared()
    }
}
