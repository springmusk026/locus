package dev.locus.core.data.backup

import dev.locus.core.datastore.AutoBackupPassword
import dev.locus.core.datastore.AutoBackupStore
import dev.locus.core.model.AutoBackupOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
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
        override fun save(password: CharArray) {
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

    private val work = FakeWork()
    private val password = FakePassword()
    private val access = FakeAccess()
    private val store by lazy { AutoBackupStore.inFile(File(tmp.root, "auto_backup.json"), scope) }
    private val alerts = object : AutoBackupAlerts {
        override fun failed(outcome: AutoBackupOutcome, message: String?) = Unit
        override fun clear() = Unit
    }
    private val backups by lazy { AutoBackups(store, password, work, access, alerts) }

    @Test fun `turning on needs the password and the folder, then schedules`() = runTest {
        val typed = "a long backup password".toCharArray()
        assertTrue(backups.turnOn(typed, "content://tree/Backups"))
        assertTrue(typed.all { it == '\u0000' })
        assertEquals("a long backup password", password.saved)
        assertEquals(1, work.scheduledDays)
        val s = store.current()
        assertTrue(s.enabled)
        assertEquals("Backups", s.folderName)
    }

    @Test fun `a folder whose access can't be kept leaves it off`() = runTest {
        access.grants = false
        assertFalse(backups.turnOn("a long backup password".toCharArray(), "content://tree/Backups"))
        assertFalse(store.current().enabled)
        assertNull(work.scheduledDays)
        assertNull(password.saved)
    }

    @Test fun `weekly reschedules, off cancels and forgets the password, start follows the setting`() = runTest {
        backups.turnOn("a long backup password".toCharArray(), "content://tree/Backups")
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

    @Test fun `a new password clears a lost key, a new folder clears a lost folder and releases the old one`() = runTest {
        backups.turnOn("a long backup password".toCharArray(), "content://tree/Backups")
        store.update { it.copy(lastOutcome = AutoBackupOutcome.KeyLost) }
        backups.changePassword("another long password".toCharArray())
        assertNull(store.current().lastOutcome)
        assertEquals("another long password", password.saved)
        store.update { it.copy(lastOutcome = AutoBackupOutcome.FolderLost) }
        assertTrue(backups.changeFolder("content://tree/Other"))
        assertNull(store.current().lastOutcome)
        assertEquals(listOf("content://tree/Backups"), access.released)
        assertEquals("Other", store.current().folderName)
    }
}
