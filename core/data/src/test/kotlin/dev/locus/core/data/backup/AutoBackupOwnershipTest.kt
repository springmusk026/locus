package dev.locus.core.data.backup

import dev.locus.core.datastore.AutoBackupStore
import dev.locus.core.model.AutoBackupOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Retention deletes only the automatic backups this install recorded in the folder (#861): phones that share a
 * folder keep their own, files from before records are left alone, and a failed delete is tried again.
 */
class AutoBackupOwnershipTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun stop() = scope.cancel()

    private fun auto(at: Long) = autoBackupName(at)

    @Test fun `two phones sharing one folder each keep their own number`() = runTest {
        val shared = DiskFolder(tmp.newFolder("shared"))
        // The second phone backs up an hour after the first, so their names never clash.
        val a = Install.make(tmp, scope, { shared }, keep = 2)
        val b = Install.make(tmp, scope, { shared }, keep = 2, start = JAN_1 + 3_600_000)
        repeat(4) {
            assertEquals(AutoBackupRun.Done, a.runner.run())
            assertEquals(AutoBackupRun.Done, b.runner.run())
            a.now += DAY
            b.now += DAY
        }
        val aKept = listOf(auto(JAN_1 + 2 * DAY), auto(JAN_1 + 3 * DAY))
        val bKept = listOf(auto(JAN_1 + 2 * DAY + 3_600_000), auto(JAN_1 + 3 * DAY + 3_600_000))
        assertEquals((aKept + bKept).sorted(), shared.list())
        assertEquals(aKept, a.store.current().recorded[FOLDER_URI])
        assertEquals(bKept, b.store.current().recorded[FOLDER_URI])
    }

    @Test fun `settings from before records load and delete nothing that was there`() = runTest {
        val folder = DiskFolder(tmp.newFolder("backups"))
        val old = (1..3).map { auto(JAN_1 - it * DAY) }
        old.forEach { folder.file(it).writeText("an older backup") }
        // The settings file as an older version wrote it: no records.
        val file = File(tmp.newFolder(), "auto_backup.json").apply {
            writeText("""{"enabled":true,"everyDays":1,"keep":1,"folderUri":"$FOLDER_URI","folderName":"Backups","lastOutcome":"Success"}""")
        }
        val install = Install.make(tmp, scope, { folder }, keep = 1, storeFile = file)
        assertEquals(1, install.store.current().keep)
        assertEquals(emptyMap(), install.store.current().recorded)
        install.runner.run()
        assertEquals((old + auto(JAN_1)).sorted(), folder.list())
        assertEquals(listOf(auto(JAN_1)), install.store.current().recorded[FOLDER_URI])
        assertEquals(AutoBackupOutcome.Success, install.store.current().lastOutcome)
    }

    @Test fun `another folder starts empty, and back in the first one retention carries on`() = runTest {
        val first = DiskFolder(tmp.newFolder("first"))
        val second = DiskFolder(tmp.newFolder("second"))
        val other = "content://tree/other"
        val install = Install.make(tmp, scope, { if (it == other) second else first }, keep = 1)
        install.runner.run()
        val inFirst = auto(JAN_1)
        // The user copied the first folder's backup into the second: the same name, but not this install's there.
        first.file(inFirst).copyTo(second.file(inFirst))
        install.store.update { it.copy(folderUri = other) }
        install.now += DAY
        install.runner.run()
        assertEquals(listOf(inFirst, auto(JAN_1 + DAY)), second.list())
        assertEquals(listOf(auto(JAN_1 + DAY)), install.store.current().recorded[other])
        // Back to the first folder (the same URI): its record is still there, so its oldest goes.
        install.store.update { it.copy(folderUri = FOLDER_URI) }
        install.now += DAY
        install.runner.run()
        assertEquals(listOf(auto(JAN_1 + 2 * DAY)), first.list())
        assertEquals(listOf(auto(JAN_1 + DAY)), install.store.current().recorded[other])
    }

    @Test fun `a delete that fails stays recorded and is tried again`() = runTest {
        val folder = DiskFolder(tmp.newFolder("backups"))
        val install = Install.make(tmp, scope, { folder }, keep = 1)
        install.runner.run()
        val first = auto(JAN_1)
        folder.failDelete = { it == first }
        install.now += DAY
        install.runner.run()
        assertEquals(listOf(first, auto(JAN_1 + DAY)), folder.list())
        assertEquals(listOf(first, auto(JAN_1 + DAY)), install.store.current().recorded[FOLDER_URI])
        folder.failDelete = { false }
        install.now += DAY
        install.runner.run()
        assertEquals(listOf(auto(JAN_1 + 2 * DAY)), folder.list())
        assertEquals(listOf(auto(JAN_1 + 2 * DAY)), install.store.current().recorded[FOLDER_URI])
    }

    @Test fun `a recorded name missing from the listing stays recorded`() = runTest {
        val folder = DiskFolder(tmp.newFolder("backups"))
        val install = Install.make(tmp, scope, { folder }, keep = 1)
        // Synced from this phone, not listed yet.
        val late = auto(JAN_1 - DAY)
        install.store.update { it.withRecorded(FOLDER_URI, listOf(late)) }
        install.runner.run()
        assertEquals(listOf(late, auto(JAN_1)), install.store.current().recorded[FOLDER_URI])
        assertEquals(listOf(auto(JAN_1)), folder.list())
    }

    @Test fun `the record keeps the newest names, and only automatic backup names`() {
        val settings = dev.locus.core.model.AutoBackupSettings()
        val names = (0 until MAX_RECORDED_PER_FOLDER + 20).map { auto(JAN_1 + it * DAY) }
        val kept = settings.withRecorded(FOLDER_URI, names.shuffled() + "locus-2026-01-01.locusbackup").recorded.getValue(FOLDER_URI)
        assertEquals(names.takeLast(MAX_RECORDED_PER_FOLDER), kept)
        assertNull(settings.withRecorded(FOLDER_URI, names).withoutRecorded(FOLDER_URI, names.last()).recordedIn(FOLDER_URI).find { it == names.last() })
        assertTrue(settings.withRecorded("content://tree/other", names).recordedIn(FOLDER_URI).isEmpty())
    }

    @Test fun `nothing in a backup carries the record`() = runTest {
        // The app's layout: the record's file beside settings.json, in the same folder.
        val datastore = tmp.newFolder("datastore")
        val store = AutoBackupStore.inFile(File(datastore, AutoBackupStore.FILE_NAME), scope)
        val marker = auto(JAN_1 - 7 * DAY)
        store.update { it.copy(enabled = true, folderUri = FOLDER_URI).withRecorded(FOLDER_URI, listOf(marker)) }
        assertTrue(File(datastore, AutoBackupStore.FILE_NAME).readText().contains(marker))
        val bytes = wholeBackup(phoneSources(tmp, settingsDir = datastore))
        val opened = BackupCrypto.open(bytes.inputStream())
        val staged = tmp.newFolder("staged")
        BackupArchive.extract(BackupCrypto.decrypt(opened, BackupCrypto.unlock(opened, TEST_SECRET.toCharArray())), staged, 8, NO_DATABASE_CHECK)
        val files = staged.walk().filter { it.isFile }.toList()
        assertTrue(files.isNotEmpty())
        assertTrue(files.none { it.name == AutoBackupStore.FILE_NAME }, files.toString())
        assertTrue(files.none { String(it.readBytes(), Charsets.ISO_8859_1).contains(marker) }, files.toString())
    }
}
