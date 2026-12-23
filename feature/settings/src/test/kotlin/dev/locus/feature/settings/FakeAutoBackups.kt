package dev.locus.feature.settings

import androidx.datastore.core.DataStore
import dev.locus.core.data.backup.AutoBackupAlerts
import dev.locus.core.data.backup.AutoBackupWork
import dev.locus.core.data.backup.AutoBackups
import dev.locus.core.data.backup.BackupFolder
import dev.locus.core.data.backup.BackupFolderAccess
import dev.locus.core.data.backup.FolderLostException
import dev.locus.core.data.backup.NewBackupFile
import dev.locus.core.datastore.AutoBackupPassword
import dev.locus.core.datastore.AutoBackupStore
import dev.locus.core.model.AutoBackupOutcome
import dev.locus.core.model.AutoBackupSettings
import dev.locus.core.testing.InMemoryDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.IOException

/** The real [AutoBackups] over in-memory fakes, for [AutoBackupViewModel]'s tests. */
internal class FakeAutoBackups(initial: AutoBackupSettings = AutoBackupSettings()) {
    val data = FlakyStore(InMemoryDataStore(initial))
    val password = FakePassword()
    val work = FakeWork()
    val access = FakeAccess()
    val folder = FakeFolder()
    val autoBackups = AutoBackups(AutoBackupStore(data), password, work, access, NoAlerts) { folder }

    /** The backup folder's file names; [lost] makes listing it fail as a revoked grant does. */
    class FakeFolder : BackupFolder {
        val files = java.util.concurrent.CopyOnWriteArrayList<String>()
        @Volatile var lost = false
        override fun names(): List<String> = if (lost) throw FolderLostException("revoked") else files.toList()
        override fun create(name: String): NewBackupFile = throw IOException("not in these tests")
        override fun open(name: String): java.io.InputStream = throw IOException("not in these tests")
        override fun delete(name: String) {
            files.remove(name)
        }
    }

    /** A store whose writes fail, as a full disk would. */
    class FlakyStore(private val inner: InMemoryDataStore<AutoBackupSettings>) : DataStore<AutoBackupSettings> {
        @Volatile var fail = false
        val value: AutoBackupSettings get() = inner.value
        override val data: Flow<AutoBackupSettings> get() = inner.data
        override suspend fun updateData(transform: suspend (t: AutoBackupSettings) -> AutoBackupSettings): AutoBackupSettings {
            if (fail) throw IOException("No space left on device")
            return inner.updateData(transform)
        }
    }

    /** Keeps every array it's handed, and the text it held then. */
    class FakePassword : AutoBackupPassword {
        val given = java.util.concurrent.CopyOnWriteArrayList<CharArray>()
        @Volatile var saved: String? = null
        @Volatile var failSave = false
        override fun save(password: CharArray) {
            given += password
            if (failSave) throw IOException("fake Keystore failure")
            saved = String(password)
        }
        override fun load() = saved?.let { AutoBackupPassword.Loaded.Present(it.toCharArray()) } ?: AutoBackupPassword.Loaded.Missing
        override fun clear() {
            saved = null
        }
    }

    class FakeWork : AutoBackupWork {
        /** The days between backups while scheduled; null while not. */
        val scheduled = MutableStateFlow<Int?>(null)
        @Volatile var runs = 0
        override val running = MutableStateFlow(false)
        override fun schedule(everyDays: Int) {
            scheduled.value = everyDays
        }
        override fun cancel() {
            scheduled.value = null
        }
        override fun runNow() {
            runs++
        }
    }

    class FakeAccess : BackupFolderAccess {
        @Volatile var grants = true
        val taken = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun take(uri: String): String? = if (grants) uri.substringAfterLast('/').also { taken += uri } else null
        override fun release(uri: String) = Unit
    }

    private object NoAlerts : AutoBackupAlerts {
        override fun failed(outcome: AutoBackupOutcome, message: String?) = Unit
        override fun clear() = Unit
    }
}
