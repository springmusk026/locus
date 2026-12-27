package dev.locus.core.data.backup

import android.app.Application
import dev.locus.core.datastore.AutoBackupPassword
import dev.locus.core.model.AutoBackupOutcome
import dev.locus.core.testing.Steps
import dev.locus.core.testing.Stop
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.everyStep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.File
import java.io.OutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A backup by the app's own [BackupManager], stopped at every change it makes on the disk, by a full disk, a cancel or
 * the process dying (#874; docs/TESTING.md, "Stopped at every step"). Afterwards there is a whole new backup or a clear
 * failure, and the earlier good one is still there.
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class BackupStoppedAtEveryStepTest {
    @get:Rule val quick = QuickPasswords()

    private val idleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val idle by lazy { TestGraph(idleScope) }

    @After
    fun close() = idleScope.cancel()

    private val used by lazy { runBlocking { UsedPhone("Ada").disk(idle) } }

    /** A whole backup, older than the ones the tests make. */
    private val earlier: ByteArray by lazy {
        on(used.copy()) {
            it.backUp()
            it.picked.readBytes()
        }
    }

    private fun <T> on(disk: PhoneDisk, steps: Steps = Steps(), block: suspend (BackupPhone) -> T): T = runBlocking {
        val phone = BackupPhone(disk, idle, steps)
        try {
            phone.start()
            block(phone)
        } finally {
            phone.close()
            disk.delete()
        }
    }

    private suspend fun BackupPhone.assertWhole(file: File, what: String) {
        val opened = runCatching { manager.verify(android.net.Uri.fromFile(file), BackupPhone.password()) { _, _ -> } }
        assertTrue(opened.isSuccess, "$what: ${opened.exceptionOrNull()}")
        leavePreview()
    }

    /** One backup into the picked file, which holds [held] bytes, stopped by [steps]. */
    private fun manual(steps: Steps, options: BackupOptions, held: ByteArray) {
        val disk = used.copy()
        val left = on(disk, steps) { phone ->
            phone.picked.writeBytes(held)
            val before = phone.contents()
            steps.arm()
            val made = phone.asked { backUp(options) }
            if (steps.alive) {
                assertEquals(before, phone.contents(), "the phone's own data")
                when {
                    made.isSuccess -> phone.assertWhole(phone.picked, "a backup reported as saved")
                    held.isEmpty() && !phone.picked.exists() -> Unit
                    held.isEmpty() && phone.picked.length() == 0L -> fail("a failed backup left its empty file: ${made.exceptionOrNull()}")
                    // Cancelled once it was being copied in: the copy runs to its end. An empty file never stays.
                    !phone.picked.readBytes().contentEquals(held) -> {
                        assertEquals(Stop.CANCELLED, steps.how, "the picked file was changed by ${made.exceptionOrNull()}")
                        phone.assertWhole(phone.picked, "a backup cancelled too late")
                    }
                }
                assertEquals(emptyList(), phone.leftovers())
                assertEquals(emptyList(), phone.manager.recoveryCopies().first())
            }
            phone.end()
        }
        on(left) { phone ->
            assertEquals(emptyList(), phone.leftovers(), "an unencrypted copy of the chats stayed in the cache")
            val now = phone.picked.takeIf { it.isFile }?.readBytes() ?: ByteArray(0)
            if (held.isNotEmpty() && !now.contentEquals(held)) {
                val kept = phone.manager.recoveryCopies().first().map { File(phone.context.filesDir, "backup-recovery/${it.name}").readBytes() }
                if (kept.isEmpty()) phone.assertWhole(phone.picked, "neither the earlier backup nor a whole new one is left")
                kept.forEach { assertContentEquals(held, it, "the kept copy of the earlier backup") }
            }
            phone.backUp(options)
            phone.assertWhole(phone.picked, "the next backup")
        }
    }

    @Test
    fun `a backup over an earlier one, with everything in it`() {
        // The longest run is one whose copy failed and was undone: it never gets to the settings.
        val steps = everyStep(MANUAL - "automatic backup settings" + setOf("picked file half written", "picked file written"), WAYS) { manual(it, BackupPhone.EVERYTHING, earlier) }
        assertTrue(steps.count { it == "backup written to the cache" } > 5, "$steps")
    }

    @Test
    fun `a backup without keys into a new file`() {
        everyStep(MANUAL, WAYS) { manual(it, BackupOptions(), ByteArray(0)) }
    }

    /** The automatic backup's folder on [phone], every change in it a step. */
    private class CountedFolder(phone: BackupPhone, private val steps: Steps) : BackupFolder {
        private val real = DiskFolder(File(phone.root, "folder").apply { mkdirs() })
        val files: List<File> get() = real.dir.listFiles().orEmpty().sortedBy { it.name }

        override fun names() = real.names()
        override fun open(name: String) = real.open(name)
        override fun size(name: String) = real.size(name)
        override fun delete(name: String) = steps.disk("automatic backup deleted") { real.delete(name) }
        override fun create(name: String): NewBackupFile {
            val file = steps.disk("automatic backup created") { real.create(name) }
            return object : NewBackupFile {
                override fun output(): OutputStream = file.output().counted(steps, "automatic backup")
                override fun discard() = steps.disk("automatic backup discarded") { file.discard() }
            }
        }
    }

    private fun runner(phone: BackupPhone, folder: BackupFolder, now: Long) = AutoBackupRunner(
        store = phone.auto,
        password = object : AutoBackupPassword {
            override fun save(password: CharArray) = Unit
            override fun load() = AutoBackupPassword.Loaded.Present(BackupPhone.password())
            override fun clear() = Unit
        },
        // As AutoBackupModule wires it.
        writer = { open, password -> phone.manager.backup(open, password, BackupOptions()) { _, _ -> phone.steps.moment("automatic backup being written") }.keysRead },
        folders = { folder },
        busy = { phone.manager.busy() },
        alerts = object : AutoBackupAlerts {
            override fun failed(outcome: AutoBackupOutcome, message: String?) = Unit
            override fun clear() = Unit
        },
        clock = { now },
    )

    @Test
    fun `an automatic backup beside an earlier one`() {
        val expected = setOf("database copied", "automatic backup created", "automatic backup half written", "automatic backup written", "automatic backup settings")
        everyStep(expected, WAYS) { steps ->
            val left = on(used.copy(), steps) { phone ->
                phone.auto.update { it.copy(enabled = true, folderUri = FOLDER_URI, keep = 3) }
                val folder = CountedFolder(phone, steps)
                assertEquals(AutoBackupRun.Done, runner(phone, folder, JAN_1).run())
                steps.arm()
                phone.asked { runner(phone, folder, JAN_1 + DAY).run() }
                phone.end()
            }
            on(left) { phone ->
                val folder = CountedFolder(phone, phone.steps)
                phone.assertWhole(folder.files.first { it.name == autoBackupName(JAN_1) }, "the earlier backup")
                assertEquals(emptyList(), phone.leftovers())
                assertEquals(AutoBackupRun.Done, runner(phone, folder, JAN_1 + 2 * DAY).run())
                assertEquals(AutoBackupOutcome.Success, phone.auto.current().lastOutcome)
                assertTrue(autoBackupName(JAN_1 + 2 * DAY) in folder.names())
                // A partial file would be found here: the next run deletes it.
                folder.files.forEach { phone.assertWhole(it, it.name) }
            }
        }
    }

    private companion object {
        /** [Stop.CANCELLED_AFTER] is the same here: no write is awaited, so a cancel is seen after it either way. */
        val WAYS = listOf(Stop.KILLED, Stop.CANCELLED, Stop.FAILED)
        val MANUAL = setOf("database copied", "backup written to the cache", "picked file emptied", "automatic backup settings")
    }
}
