package dev.locus.core.data.backup

import android.app.Application
import androidx.core.app.NotificationManagerCompat
import androidx.work.ListenableWorker
import androidx.work.ListenableWorker.Result
import androidx.work.WorkInfo
import dev.locus.core.data.R
import dev.locus.core.data.tasks.postedTexts
import dev.locus.core.data.tasks.testWorker
import dev.locus.core.datastore.AutoBackupPassword
import dev.locus.core.datastore.AutoBackupStore
import dev.locus.core.model.AutoBackupOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowSystemClock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The automatic backup job's doWork, with the runner it's given in production and the real notification: what
 * WorkManager is told (success or retry) for each way a backup ends, and when the user is told.
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class AutoBackupWorkerTest {
    @get:Rule val tmp = TemporaryFolder()

    private val context = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun stop() = scope.cancel()

    /** A folder in memory; [lost] makes it behave like a revoked grant. */
    private class MemoryFolder : BackupFolder {
        val files = linkedMapOf<String, ByteArrayOutputStream>()
        var lost = false
        var onList: () -> Unit = {}

        override fun names(): List<String> {
            onList()
            return if (lost) throw FolderLostException("revoked") else files.keys.toList()
        }

        override fun create(name: String): NewBackupFile {
            val out = ByteArrayOutputStream().also { files[name] = it }
            return object : NewBackupFile {
                override fun output(): OutputStream = out
                override fun discard() {
                    files.remove(name)
                }
            }
        }

        override fun open(name: String): java.io.InputStream = files[name]?.toByteArray()?.inputStream() ?: throw IOException("no $name")

        override fun delete(name: String) {
            files.remove(name)
        }
    }

    private class Password(var loaded: AutoBackupPassword.Loaded) : AutoBackupPassword {
        override fun save(password: CharArray) = Unit
        override fun load(): AutoBackupPassword.Loaded = (loaded as? AutoBackupPassword.Loaded.Present)?.let { AutoBackupPassword.Loaded.Present(it.password.copyOf()) } ?: loaded
        override fun clear() = Unit
    }

    private class Setup(val store: AutoBackupStore, val folder: MemoryFolder, val password: Password, val runner: AutoBackupRunner) {
        var writeError: IOException? = null
        var busy = false
        var stopped = 0
        var now = 1_767_225_600_000

        /** Runs in the middle of a write. */
        var midWrite: suspend () -> Unit = {}
    }

    private suspend fun setup(enabled: Boolean = true, folderUri: String? = "content://tree/backups"): Setup {
        val store = AutoBackupStore.inFile(java.io.File(tmp.newFolder(), "auto_backup.json"), scope)
        store.update { it.copy(enabled = enabled, folderUri = folderUri, keep = 3) }
        val folder = MemoryFolder()
        val password = Password(AutoBackupPassword.Loaded.Present("fake-password".toCharArray()))
        lateinit var s: Setup
        val writer = BackupWriter { open, _ ->
            open().use { out -> out.write("fake backup".toByteArray()); s.midWrite(); s.writeError?.let { throw it } }
            true
        }
        val runner = AutoBackupRunner(store, password, writer, { folder }, { s.busy }, AutoBackupNotifier(context), { s.now }, stopSchedule = { s.stopped++ })
        s = Setup(store, folder, password, runner)
        return s
    }

    private suspend fun Setup.work(attempt: Int = 0): Result = testWorker(context, attempt = attempt) { c, p -> AutoBackupWorker(c, p, runner) }.doWork()

    /** What WorkManager 2.12 does to a running job (`awaitWithin`): the reason first, then its future is cancelled. */
    @Suppress("RestrictedApi")
    private fun stop(worker: ListenableWorker, result: Future<*>, reason: Int) {
        worker.stop(reason)
        result.cancel(true)
    }

    /** Starts the job as WorkManager does and stops it for [reason] in the middle of the write. */
    private suspend fun Setup.stoppedMidWrite(reason: Int) {
        val writing = CompletableDeferred<Unit>()
        midWrite = { writing.complete(Unit); awaitCancellation() }
        val worker = testWorker(context) { c, p -> AutoBackupWorker(c, p, runner) }
        val result = worker.startWork()
        writing.await()
        stop(worker, result, reason)
        midWrite = {}
        settled()
    }

    /** Waits for a stopped job's cleanup, on another thread: a run gets the lock only after it, and does nothing while off. */
    private suspend fun Setup.settled() {
        store.update { it.copy(enabled = false) }
        while (runner.run() == AutoBackupRun.Retry) yield()
        store.update { it.copy(enabled = true) }
    }

    private fun failedTitle() = context.getString(R.string.data_auto_backup_failed_title)

    @Test
    fun `a backup that works succeeds, writes the file and posts nothing`() = runTest {
        val s = setup()
        assertEquals(Result.success(), s.work())
        assertEquals(listOf("locus-auto-20260101-000000.locusbackup"), s.folder.files.keys.toList())
        assertEquals(AutoBackupOutcome.Success, s.store.current().lastOutcome)
        assertEquals(emptyList(), context.postedTexts())
    }

    @Test
    fun `turned off or without a folder it succeeds and does nothing`() = runTest {
        val off = setup(enabled = false)
        assertEquals(Result.success(), off.work())
        assertTrue(off.folder.files.isEmpty())
        assertNull(off.store.current().lastRunAt)
        val noFolder = setup(folderUri = null)
        assertEquals(Result.success(), noFolder.work())
        assertTrue(noFolder.folder.files.isEmpty())
        assertNull(noFolder.store.current().lastRunAt)
        assertEquals(emptyList(), context.postedTexts())
    }

    @Test
    fun `a manual backup or restore under way is retried, with nothing written or posted`() = runTest {
        val s = setup()
        s.busy = true
        assertEquals(Result.retry(), s.work())
        assertTrue(s.folder.files.isEmpty())
        assertEquals(emptyList(), context.postedTexts())
    }

    @Test
    fun `a passing write error is retried until the last attempt, which succeeds and tells the user`() = runTest {
        val s = setup()
        s.writeError = IOException("disk went away")
        assertEquals(Result.retry(), s.work(attempt = 0))
        assertEquals(Result.retry(), s.work(attempt = AutoBackupRunner.MAX_ATTEMPTS - 2))
        assertNull(s.store.current().lastOutcome)
        assertEquals(emptyList(), context.postedTexts())
        assertEquals(Result.success(), s.work(attempt = AutoBackupRunner.MAX_ATTEMPTS - 1))
        assertEquals(AutoBackupOutcome.Failed, s.store.current().lastOutcome)
        assertTrue(s.folder.files.isEmpty(), "the half-written file is gone")
        val posted = context.postedTexts()
        assertTrue(failedTitle() in posted, posted.toString())
        assertTrue(context.getString(R.string.data_auto_backup_failed_text) in posted, posted.toString())
    }

    @Test
    fun `a lost folder succeeds without a retry and says so, and the next backup that works takes it back`() = runTest {
        val s = setup()
        s.folder.lost = true
        assertEquals(Result.success(), s.work())
        assertEquals(AutoBackupOutcome.FolderLost, s.store.current().lastOutcome)
        assertTrue(context.getString(R.string.data_auto_backup_folder_lost) in context.postedTexts())
        s.folder.lost = false
        assertEquals(Result.success(), s.work())
        assertEquals(emptyList(), context.postedTexts())
    }

    @Test
    fun `no saved password succeeds, asks for it and stops the schedule`() = runTest {
        val s = setup()
        s.password.loaded = AutoBackupPassword.Loaded.Missing
        assertEquals(Result.success(), s.work())
        assertTrue(s.folder.files.isEmpty())
        assertTrue(context.getString(R.string.data_auto_backup_password_needed) in context.postedTexts())
        assertEquals(1, s.stopped)
    }

    @Test
    fun `a key store that isn't ready is retried, and only the last attempt tells the user`() = runTest {
        val s = setup()
        s.password.loaded = AutoBackupPassword.Loaded.Unavailable
        assertEquals(Result.retry(), s.work(attempt = 0))
        assertEquals(emptyList(), context.postedTexts())
        assertEquals(Result.success(), s.work(attempt = AutoBackupRunner.MAX_ATTEMPTS - 1))
        assertEquals(AutoBackupOutcome.KeyUnavailable, s.store.current().lastOutcome)
        assertTrue(context.getString(R.string.data_auto_backup_key_unavailable) in context.postedTexts())
        assertEquals(0, s.stopped)
    }

    @Test
    fun `a backup Android stops for time says so, keeps the good ones and leaves no half-written file`() = runBlocking {
        val s = setup()
        assertEquals(Result.success(), s.work())
        val good = s.now
        s.now += DAY
        s.stoppedMidWrite(WorkInfo.STOP_REASON_TIMEOUT)
        val after = s.store.current()
        assertEquals(AutoBackupOutcome.OutOfTime, after.lastOutcome)
        assertEquals(s.now, after.lastRunAt)
        assertEquals(good, after.lastSuccessAt)
        assertEquals(listOf("locus-auto-20260101-000000.locusbackup"), s.folder.files.keys.toList())
        assertTrue(context.getString(R.string.data_auto_backup_out_of_time) in context.postedTexts())
        // The next one that works takes the notice back.
        s.now += DAY
        assertEquals(Result.success(), s.work())
        assertEquals(AutoBackupOutcome.Success, s.store.current().lastOutcome)
        assertEquals(emptyList(), context.postedTexts())
    }

    @Test
    fun `stopped for time again the same day it stays quiet, and the next day it says so again`() = runBlocking {
        val s = setup()
        s.stoppedMidWrite(WorkInfo.STOP_REASON_TIMEOUT)
        assertTrue(failedTitle() in context.postedTexts())
        NotificationManagerCompat.from(context).cancelAll()
        s.now += DAY / 24
        s.stoppedMidWrite(WorkInfo.STOP_REASON_TIMEOUT)
        assertEquals(emptyList(), context.postedTexts())
        s.now += DAY
        s.stoppedMidWrite(WorkInfo.STOP_REASON_TIMEOUT)
        assertTrue(failedTitle() in context.postedTexts())
    }

    @Test
    fun `a backup stopped because the phone was picked up is left for the next try, as before`() = runBlocking {
        val s = setup()
        s.stoppedMidWrite(WorkInfo.STOP_REASON_CONSTRAINT_DEVICE_IDLE)
        assertNull(s.store.current().lastOutcome)
        assertTrue(s.folder.files.isEmpty())
        assertEquals(emptyList(), context.postedTexts())
    }

    @Test
    @Config(sdk = [29])
    fun `before Android 12 a long run that fails by itself isn't called out of time`() = runTest {
        val s = setup()
        s.midWrite = { ShadowSystemClock.advanceBy(Duration.ofMinutes(10)) }
        s.writeError = IOException("disk went away")
        assertEquals(Result.retry(), s.work(attempt = 0))
        assertNull(s.store.current().lastOutcome)
        assertEquals(emptyList(), context.postedTexts())
        assertEquals(Result.success(), s.work(attempt = AutoBackupRunner.MAX_ATTEMPTS - 1))
        assertEquals(AutoBackupOutcome.Failed, s.store.current().lastOutcome)
        assertFalse(context.getString(R.string.data_auto_backup_out_of_time) in context.postedTexts())
    }

    @Test
    @Config(sdk = [29])
    fun `before Android 12 a stop at the limit counts as one for time, and an earlier one doesn't`() = runBlocking {
        val s = setup()
        s.stoppedMidWrite(WorkInfo.STOP_REASON_UNKNOWN)
        assertNull(s.store.current().lastOutcome)
        val writing = CompletableDeferred<Unit>()
        s.midWrite = { writing.complete(Unit); awaitCancellation() }
        val worker = testWorker(context) { c, p -> AutoBackupWorker(c, p, s.runner) }
        val result = worker.startWork()
        writing.await()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
        stop(worker, result, WorkInfo.STOP_REASON_UNKNOWN)
        s.settled()
        assertEquals(AutoBackupOutcome.OutOfTime, s.store.current().lastOutcome)
    }

    @Test
    fun `a stop for time once the file is whole isn't called a failure`() = runBlocking {
        val s = setup()
        // The file is written; the stop comes while what is left over is tidied up.
        val worker = testWorker(context) { c, p -> AutoBackupWorker(c, p, s.runner) }
        val started = CompletableFuture<Future<*>>()
        val stopped = CompletableDeferred<Unit>()
        s.folder.onList = {
            if (s.folder.files.isNotEmpty() && !stopped.isCompleted) {
                stop(worker, started.get(), WorkInfo.STOP_REASON_TIMEOUT)
                stopped.complete(Unit)
            }
        }
        started.complete(worker.startWork())
        stopped.await()
        s.settled()
        assertTrue(s.store.current().lastOutcome != AutoBackupOutcome.OutOfTime)
        assertEquals(emptyList(), context.postedTexts())
        assertTrue(s.folder.files.isNotEmpty())
    }
}
