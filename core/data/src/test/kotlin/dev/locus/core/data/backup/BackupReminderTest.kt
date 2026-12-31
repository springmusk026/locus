package dev.locus.core.data.backup

import android.app.Application
import android.content.Context
import android.net.Uri
import dev.locus.core.data.integrity.PolicyIntegrity
import dev.locus.core.database.DatabaseBackup
import dev.locus.core.datastore.AutoBackupStore
import dev.locus.core.datastore.EndpointIntegrityKey
import dev.locus.core.datastore.InstructionIntegrityKey
import dev.locus.core.datastore.IntegrityAlerts
import dev.locus.core.datastore.KeystoreIntegrityKey
import dev.locus.core.model.AutoBackupOutcome
import dev.locus.core.model.AutoBackupSettings
import dev.locus.core.testing.InMemoryDataStore
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.File
import java.io.IOException
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * When Home's backup reminder is over (docs/design/backup.md, "The reminder on Home"): the settings it reads, and the
 * app's own [BackupManager] closing it after a manual backup and a restore, over a real database and files.
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class BackupReminderTest {
    @get:Rule val tmp = TemporaryFolder()

    private val context: Context = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val data = InMemoryDataStore(AutoBackupSettings())
    private val reminder = BackupReminder(AutoBackupStore(data))
    private var database: Any? = null

    @After
    fun close() {
        database?.let { it.javaClass.getMethod("close").invoke(it) }
        scope.cancel()
    }

    /** The app's database, by reflection as in [RestoredRoomOpenTest]: Room isn't on this module's compile classpath. */
    private fun databaseBackup(): DatabaseBackup {
        context.getDatabasePath(DatabaseBackup.NAME).parentFile?.mkdirs()
        val module = Class.forName("dev.locus.core.database.DatabaseModule")
        val db = module.getMethod("database", Context::class.java).invoke(module.getField("INSTANCE").get(null), context)
        database = db
        return DatabaseBackup::class.java.constructors.single { it.parameterCount == 1 }.newInstance(db) as DatabaseBackup
    }

    private fun manager(): BackupManager {
        val g = TestGraph(scope)
        val integrity = PolicyIntegrity(g.settingsStore, g.home, IntegrityAlerts(), KeystoreIntegrityKey(), EndpointIntegrityKey(), InstructionIntegrityKey(), scope)
        val network = dev.locus.core.data.network.NetworkSettingsRepository(context, g.settingsStore, g.secrets)
        return BackupManager(context, databaseBackup(), g.secrets, { g.runner }, { g.tasks }, scope, integrity, g.database.projectDao, reminder, ThisPhoneReader(g.secrets, g.home, g.keyOrigins, network, integrity) { g.tasks })
    }

    private fun password() = "a long backup password".toCharArray()

    private suspend fun BackupManager.save(file: File) = backup(Uri.fromFile(file), password(), BackupOptions()) { _, _ -> }

    @Test
    fun `a manual backup that was saved ends the reminder, a failed one doesn't`(): Unit = runBlocking {
        val manager = manager()
        assertTrue(reminder.open.first())
        // A folder: nothing can be written there.
        assertFailsWith<IOException> { manager.save(tmp.newFolder()) }
        assertTrue(reminder.open.first())
        manager.save(tmp.newFile())
        assertFalse(reminder.open.first())
    }

    @Test
    fun `a restore ends it on a phone that never made a backup, checking the file doesn't`(): Unit = runBlocking {
        val manager = manager()
        val file = tmp.newFile()
        manager.save(file)
        // The new phone: its own automatic backup settings, which no backup carries.
        data.updateData { AutoBackupSettings() }
        manager.verify(Uri.fromFile(file), password()) { _, _ -> }
        assertTrue(reminder.open.first())
        // Sealing restored agent files needs the Android Keystore, which the JVM doesn't have; this isn't about them.
        File(PendingRestore.forApp(context).staged, BackupArchive.AGENT_HOME).deleteRecursively()
        manager.confirmRestore()
        assertFalse(reminder.open.first())
    }

    @Test
    fun `automatic backups end it once turned on, and it stays over when they are turned off`(): Unit = runBlocking {
        suspend fun openWith(s: AutoBackupSettings): Boolean {
            data.updateData { s }
            return reminder.open.first()
        }
        assertTrue(openWith(AutoBackupSettings()))
        // The folder picker is still open: nothing is turned on yet.
        assertTrue(openWith(AutoBackupSettings(setupPending = true)))
        val on = AutoBackupSettings(enabled = true, folderUri = "content://tree/Backups")
        assertFalse(openWith(on))
        // Failing every night: the notification and Settings say so, not a second card.
        assertFalse(openWith(on.copy(lastOutcome = AutoBackupOutcome.FolderLost)))
        // Turned off, as AutoBackups.turnOff leaves it.
        assertFalse(openWith(on.copy(enabled = false)))
        assertFalse(openWith(AutoBackupSettings(lastSuccessAt = 1L)))
    }

    @Test
    fun `dismissing ends it, and a store that can't be written doesn't throw`(): Unit = runBlocking {
        reminder.close()
        assertFalse(reminder.open.first())
        val broken = object : androidx.datastore.core.DataStore<AutoBackupSettings> by InMemoryDataStore(AutoBackupSettings()) {
            override suspend fun updateData(transform: suspend (t: AutoBackupSettings) -> AutoBackupSettings): AutoBackupSettings = throw IOException("No space left on device")
        }
        BackupReminder(AutoBackupStore(broken)).close()
    }
}
