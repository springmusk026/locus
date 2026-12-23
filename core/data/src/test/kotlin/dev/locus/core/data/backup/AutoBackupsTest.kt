package dev.locus.core.data.backup

import androidx.datastore.core.DataStore
import dev.locus.core.datastore.AutoBackupPassword
import dev.locus.core.datastore.AutoBackupStore
import dev.locus.core.model.AutoBackupOutcome
import dev.locus.core.model.AutoBackupSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutoBackupsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun stop() = scope.cancel()

    private class FakeWork : AutoBackupWork {
        var scheduledDays: Int? = null
        override fun schedule(everyDays: Int) {
            scheduledDays = everyDays
        }
        override fun cancel() {
            scheduledDays = null
        }
        override fun runNow() = Unit
        override val running: Flow<Boolean> = flowOf(false)
    }

    private class FakePassword : AutoBackupPassword {
        var saved: String? = null
        var failSave = false
        override fun save(password: CharArray) {
            if (failSave) throw IOException("Keystore broken")
            saved = String(password)
        }
        override fun load() = saved?.let { AutoBackupPassword.Loaded.Present(it.toCharArray()) } ?: AutoBackupPassword.Loaded.Missing
        override fun clear() {
            saved = null
        }
    }

    private class FakeAccess(var grants: Boolean = true) : BackupFolderAccess {
        val released = mutableListOf<String>()
        override fun take(uri: String): String? = if (grants) uri.substringAfterLast('/') else null
        override fun release(uri: String) {
            released += uri
        }
    }

    /** A store whose writes can be made to fail, as a full disk would. */
    private class FlakyStore(private val inner: DataStore<AutoBackupSettings>) : DataStore<AutoBackupSettings> {
        var fail = false
        override val data: Flow<AutoBackupSettings> get() = inner.data
        override suspend fun updateData(transform: suspend (t: AutoBackupSettings) -> AutoBackupSettings): AutoBackupSettings {
            if (fail) throw IOException("No space left on device")
            return inner.updateData(transform)
        }
    }

    private val work = FakeWork()
    private val password = FakePassword()
    private val access = FakeAccess()
    private val raw by lazy { AutoBackupStore.inFile(File(tmp.root, "auto_backup.json"), scope) }
    private val flaky by lazy {
        // The same file through a wrapper: reads pass through, writes can fail.
        val inner = object : DataStore<AutoBackupSettings> {
            override val data: Flow<AutoBackupSettings> get() = raw.settings
            override suspend fun updateData(transform: suspend (t: AutoBackupSettings) -> AutoBackupSettings) = raw.update { s ->
                kotlinx.coroutines.runBlocking { transform(s) }
            }
        }
        FlakyStore(inner)
    }
    private val store by lazy { AutoBackupStore(flaky) }
    private val alerts = object : AutoBackupAlerts {
        override fun failed(outcome: AutoBackupOutcome, message: String?) = Unit
        override fun clear() = Unit
    }
    private val folders: (String) -> BackupFolder = { DiskFolder(tmp.root) }
    private val backups by lazy { AutoBackups(store, password, work, access, alerts, folders) }

    private suspend fun turnOn(uri: String = "content://tree/Backups"): Boolean {
        backups.beginSetup("a long backup password".toCharArray())
        return backups.pickedFolder(uri)
    }

    @Test fun `turning on saves the password at once, then the folder finishes it and schedules`() = runTest {
        val typed = "a long backup password".toCharArray()
        backups.beginSetup(typed)
        assertTrue(typed.all { it == '\u0000' })
        assertEquals("a long backup password", password.saved)
        assertTrue(store.current().setupPending)
        assertFalse(store.current().enabled)
        assertTrue(backups.pickedFolder("content://tree/Backups"))
        val s = store.current()
        assertTrue(s.enabled)
        assertFalse(s.setupPending)
        assertEquals("Backups", s.folderName)
        assertEquals(1, work.scheduledDays)
    }

    @Test fun `the folder still finishes turning on after the process died while the picker was open`() = runTest {
        backups.beginSetup("a long backup password".toCharArray())
        // A new process: a new AutoBackups over the same store and saved password, nothing in memory.
        val again = AutoBackups(store, password, work, access, alerts, folders)
        assertTrue(again.pickedFolder("content://tree/Backups"))
        assertTrue(store.current().enabled)
        assertEquals(1, work.scheduledDays)
    }

    @Test fun `cancelling the picker during setup forgets the saved password`() = runTest {
        backups.beginSetup("a long backup password".toCharArray())
        backups.pickedFolder(null)
        assertNull(password.saved)
        assertFalse(store.current().setupPending)
        assertFalse(store.current().enabled)
        assertNull(work.scheduledDays)
    }

    @Test fun `a password that can't be saved leaves nothing pending or saved`() = runTest {
        password.failSave = true
        assertFailsWith<IOException> { backups.beginSetup("a long backup password".toCharArray()) }
        assertFalse(store.current().setupPending)
        assertNull(password.saved)
    }

    @Test fun `a folder whose access can't be kept leaves it off`() = runTest {
        access.grants = false
        assertFalse(turnOn())
        assertFalse(store.current().enabled)
        assertNull(work.scheduledDays)
    }

    @Test fun `the old folder's grant is released only once the new folder is stored`() = runTest {
        turnOn()
        flaky.fail = true
        assertFailsWith<IOException> { backups.pickedFolder("content://tree/Other") }
        // The old folder is still the one in use, and its grant kept; the new grant is given back.
        assertEquals("content://tree/Backups", store.current().folderUri)
        assertEquals(listOf("content://tree/Other"), access.released)
        flaky.fail = false
        assertTrue(backups.pickedFolder("content://tree/Other"))
        assertEquals(listOf("content://tree/Other", "content://tree/Backups"), access.released)
    }

    @Test fun `settings that can't be stored leave it off, not half-enabled`() = runTest {
        backups.beginSetup("a long backup password".toCharArray())
        flaky.fail = true
        assertFailsWith<IOException> { backups.pickedFolder("content://tree/Backups") }
        flaky.fail = false
        assertFalse(store.current().enabled)
        assertNull(work.scheduledDays)
        assertEquals(listOf("content://tree/Backups"), access.released)
    }

    @Test fun `weekly reschedules, off cancels and forgets the password, start follows the setting`() = runTest {
        turnOn()
        backups.setEveryDays(7)
        assertEquals(7, work.scheduledDays)
        backups.turnOff()
        assertNull(work.scheduledDays)
        assertNull(password.saved)
        backups.start()
        assertNull(work.scheduledDays)
        store.update { it.copy(enabled = true) }
        backups.start()
        assertEquals(7, work.scheduledDays)
    }

    @Test fun `a lost key keeps the schedule off at start, and a new password starts it again`() = runTest {
        turnOn()
        store.update { it.copy(lastOutcome = AutoBackupOutcome.KeyLost) }
        work.cancel() // As the job does when the key is lost.
        backups.start()
        assertNull(work.scheduledDays)
        backups.setEveryDays(7)
        assertNull(work.scheduledDays)
        backups.changePassword("another long password".toCharArray())
        assertNull(store.current().lastOutcome)
        assertEquals("another long password", password.saved)
        assertEquals(7, work.scheduledDays)
    }

    @Test fun `a new folder clears a lost folder`() = runTest {
        turnOn()
        store.update { it.copy(lastOutcome = AutoBackupOutcome.FolderLost) }
        assertTrue(backups.pickedFolder("content://tree/Other"))
        assertNull(store.current().lastOutcome)
        assertEquals("Other", store.settings.first().folderName)
    }

    @Test fun `what this install recorded stays through a new folder, picking the old one again and turning off and on`() = runTest {
        turnOn()
        val mine = listOf(autoBackupName(JAN_1))
        store.update { it.withRecorded("content://tree/Backups", mine) }
        assertTrue(backups.pickedFolder("content://tree/Other"))
        assertTrue(store.current().recordedIn("content://tree/Other").isEmpty())
        store.update { it.copy(lastOutcome = AutoBackupOutcome.FolderLost) }
        // The same folder picked again (the same URI) carries on.
        assertTrue(backups.pickedFolder("content://tree/Backups"))
        backups.turnOff()
        turnOn()
        assertEquals(mine, store.current().recorded["content://tree/Backups"])
    }
}
