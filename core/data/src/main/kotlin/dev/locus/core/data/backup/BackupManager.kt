package dev.locus.core.data.backup

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.data.agent.OpenChatLink
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.tasks.TaskRepository
import dev.locus.core.database.DatabaseBackup
import dev.locus.core.datastore.DataStoreFiles
import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.FileTrees
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/** What the user chose to put in a backup. The vault is off unless they turn it on. */
data class BackupOptions(val includeWorkspace: Boolean = false, val includeVault: Boolean = false)

/** Sizes for the backup screen, before compression. */
data class BackupEstimate(val baseBytes: Long, val workspaceBytes: Long)

/**
 * Encrypted backup and restore of everything Locus keeps (docs/design/backup.md). Nothing leaves the
 * phone except through the file the user picks with the system picker, and only ciphertext is
 * written there. Restoring verifies the whole file first, then stages it in private storage, and
 * swaps it in on the next start ([PendingRestore]).
 */
@Singleton
class BackupManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val database: DatabaseBackup,
    private val secrets: SecretStore,
    private val runner: Provider<AgentRunner>,
    private val tasks: Provider<TaskRepository>,
    @param:ApplicationScope private val scope: CoroutineScope,
    private val integrity: dev.locus.core.data.integrity.PolicyIntegrity,
    private val projects: dev.locus.core.database.ProjectDao,
    private val reminder: BackupReminder,
    private val phone: ThisPhoneReader,
) {
    private val pending = PendingRestore.forApp(context)
    private val agentHomeDir get() = File(context.filesDir, PendingRestore.AGENT_HOME_DIR)
    private val workspaceDir get() = File(context.filesDir, PendingRestore.WORKSPACE_DIR)
    private val settingsFile get() = DataStoreFiles.file(context, DataStoreFiles.SETTINGS)

    /** Earlier backups kept because they couldn't be put back after a failed manual backup ([ManualBackup]). */
    private val recovery by lazy { RecoveryCopies(File(context.filesDir, RECOVERY_DIR)) }

    /** Runs on the staged database before a restore is offered (docs/design/backup.md, "Restore"). */
    private val databaseCheck = RestoredDatabaseCheck()
    private val databaseSchema = RestoredSchema()
    private val restoredProposals = RestoredProposals()
    private val restoredTriggers = RestoredTriggers()
    private val restoredOutbox = RestoredOutbox()

    /** A verified backup waiting for the user to confirm; the vault stays in memory only. */
    @Volatile private var verified: ExtractedBackup? = null

    /** What [verified] allows without asking, held or restored as the user chooses. */
    @Volatile private var permissions: RestoredPermissions? = null

    suspend fun estimate(): BackupEstimate = withContext(Dispatchers.IO) {
        val db = context.getDatabasePath(DatabaseBackup.NAME)
        val dbBytes = listOf(db, File(db.path + "-wal")).sumOf { it.length() }
        BackupEstimate(
            baseBytes = dbBytes + settingsFile.length() + BackupArchive.sizeOf(agentHomeDir),
            workspaceBytes = BackupArchive.sizeOf(workspaceDir),
        )
    }

    /** Whether a run is active, updated as runs start and stop; for the restore screen. */
    val runActiveFlow: Flow<Boolean> get() = runner.get().states.map { runActive() }.distinctUntilChanged()

    /** True while a chat, helper or scheduled task is running; restoring must wait. */
    fun runActive(): Boolean {
        val r = runner.get()
        return r.activeCount > 0 || r.states.value.values.any { it.running }
    }

    /**
     * Writes an encrypted backup to [target]. [onProgress] gets bytes done and the total, both
     * before compression. Returns the manifest that was written ([BackupManifest.keysRead] is for the caller only).
     *
     * The whole backup is written and checked in a temporary file in the cache first; [target] is only opened to
     * copy it in once it is complete, so a backup that fails or is cancelled leaves what [target] held as it was
     * ([ManualBackup]). The phone needs room for the backup twice at the most (and a third time when [target]
     * already holds one): a [BackupTempSpaceException] says so.
     */
    suspend fun backup(target: Uri, password: CharArray, options: BackupOptions, onProgress: (Long, Long) -> Unit): BackupManifest =
        withContext(Dispatchers.IO) {
            inFlight.incrementAndGet()
            try {
                sweepScratch()
                val scratch = File(context.cacheDir, "$SCRATCH_PREFIX${System.nanoTime()}-manual")
                ManualBackup(scratch, SafBackupTarget(context, target), password, recovery.dir).write { open ->
                    // Into the scratch file, which each attempt starts again: the picked file isn't open yet.
                    retryChangedFiles { backup(open, password, options, onProgress) }
                }.also { reminder.close() }
            } finally {
                inFlight.decrementAndGet()
                // A failed backup may have kept the earlier one (BackupNotRestoredException).
                runCatching { recovery.refresh() }
            }
        }

    /**
     * The earlier backups kept in `filesDir/backup-recovery` because they couldn't be put back after a failed manual
     * backup, newest first. Read when collected, and again after each manual backup, save and delete.
     */
    fun recoveryCopies(): Flow<List<RecoveryCopy>> = flow {
        recovery.refresh()
        emitAll(recovery.copies)
    }.flowOn(Dispatchers.IO)

    /**
     * Copies the kept copy called [name] ([RecoveryCopy.name]) into [target], a file the user picked with the save
     * dialog, and checks the file holds all of it afterwards ([RecoveryCopyNotSavedException] otherwise). By name, so a
     * save dialog that outlived the process works before the list is read again. The kept copy stays until the user
     * deletes it.
     */
    suspend fun saveRecoveryCopy(name: String, target: Uri) = withContext(Dispatchers.IO) {
        recovery.save(name, SafBackupTarget(context, target))
    }

    /** Deletes a kept copy for good; false when it couldn't be. */
    suspend fun deleteRecoveryCopy(copy: RecoveryCopy): Boolean = withContext(Dispatchers.IO) { recovery.delete(copy) }

    /**
     * [backup] to a stream [openOut] gives once the snapshot is ready (automatic backups write to a file
     * they create in the chosen folder). The stream is closed when the backup ends.
     */
    suspend fun backup(openOut: () -> OutputStream, password: CharArray, options: BackupOptions, onProgress: (Long, Long) -> Unit): BackupManifest =
        withContext(Dispatchers.IO) {
            inFlight.incrementAndGet()
            try {
                write(openOut, password, options, onProgress)
            } finally {
                inFlight.decrementAndGet()
            }
        }

    private suspend fun write(openOut: () -> OutputStream, password: CharArray, options: BackupOptions, onProgress: (Long, Long) -> Unit): BackupManifest {
        sweepScratch()
        val scratch = File(context.cacheDir, "$SCRATCH_PREFIX${System.nanoTime()}").apply { mkdirs() }
        try {
            val snapshot = File(scratch, DatabaseBackup.NAME)
            database.snapshotTo(snapshot)
            // Without the keys, the copies of chats, Activity and files lose the keys in them too (#847); with them, nothing changes.
            val cleaned = if (options.includeVault) null else NoKeysBackup.prepare(snapshot, scratch, secrets)
            val databaseFile = cleaned?.database ?: snapshot
            val sources = BackupSources(
                databaseSnapshot = databaseFile,
                settingsFile = settingsFile.takeIf { it.isFile },
                agentHome = agentHomeDir,
                workspace = workspaceDir.takeIf { options.includeWorkspace },
                vault = if (options.includeVault) secrets.exportAll() else null,
                cleaning = cleaned?.cleaning,
            )
            val plan = BackupArchive.plan(sources)
            val (versionName, versionCode) = appVersion()
            val manifest = BackupManifest(
                appVersion = versionName,
                appVersionCode = versionCode,
                schemaVersion = BackupArchive.sqliteUserVersion(databaseFile) ?: error("Snapshot isn't an SQLite file"),
                createdAt = System.currentTimeMillis(),
                sections = plan.sections,
                contentVersion = BackupArchive.CONTENT_VERSION,
                projects = projects.all().size,
                keysRead = cleaned?.keysRead ?: true,
            )
            val total = plan.totalBytes
            onProgress(0, total)
            val context = currentCoroutineContext()
            val out = openOut()
            out.buffered(256 * 1024).use { raw ->
                BackupCrypto.encrypt(raw, password).use { encrypted ->
                    BackupArchive.write(encrypted, plan, manifest) { done ->
                        context.ensureActive()
                        onProgress(done, total)
                    }
                }
            }
            onProgress(total, total)
            return manifest
        } finally {
            scratch.deleteRecursively()
        }
    }

    private val inFlight = AtomicInteger()

    /** True while a backup is being written or a restore is being checked or waits for the user's OK. */
    fun busy(): Boolean = inFlight.get() > 0 || verified != null

    /** Reads only the unencrypted header, to reject a file that isn't a backup before asking for a password. */
    suspend fun inspect(source: Uri) = withContext(Dispatchers.IO) {
        open(source).use { input -> BackupCrypto.open(input).header }
    }

    /**
     * Decrypts and checks the whole file, unpacking it into private staging. Nothing current is
     * touched. Throws [BackupException] (wrong password, damaged, newer). [onProgress] gets bytes
     * unpacked so far and the total from the manifest once it is known. The manifest says what the backup
     * allows without asking ([BackupManifest.permissions]).
     */
    suspend fun verify(source: Uri, password: CharArray, onProgress: (Long, Long) -> Unit): BackupManifest = withContext(Dispatchers.IO) {
        // An earlier restore's rollback that couldn't finish keeps its journal in the staging folder; a new stage
        // there would be thrown away with it, and the user's previous files with it (docs/design/backup.md).
        if (pending.swapInProgress()) throw BackupException(BackupError.RollbackPending)
        verified = null
        permissions = null
        pending.discard()
        val maxSchema = database.schemaVersion()
        val context = currentCoroutineContext()
        inFlight.incrementAndGet()
        try {
            val extracted = open(source).use { input ->
                val opened = BackupCrypto.open(input.buffered(256 * 1024))
                val key = BackupCrypto.unlock(opened, password)
                BackupArchive.extract(BackupCrypto.decrypt(opened, key), pending.staged, maxSchema, { databaseSchema.prepare(it).ifEmpty { databaseCheck.problems(it) } }) { done, total ->
                    context.ensureActive()
                    onProgress(done, total)
                }
            }
            // This phone's proxy passwords get their address before another proxy can be set (docs/design/network.md).
            // While they can't, the backup's proxies come back without a sign-in, and the preview says so.
            val bound = phone.bindProxyPasswords()
            val allowed = RestoredPermissions(pending.staged, keepSignIns = bound || extracted.vault != null)
            permissions = allowed
            verified = extracted
            extracted.manifest.copy(permissions = allowed.summary, proxySignInsLeftOut = allowed.signInsLeftOut)
        } catch (e: Throwable) {
            pending.discard()
            throw e
        } finally {
            inFlight.decrementAndGet()
        }
    }

    /**
     * Forgets a verified backup the user didn't restore. Called from the main thread (closing the preview,
     * leaving the screen): the stage, which can hold a whole workspace, is only renamed here and deleted on
     * IO. An earlier swap's markers are never touched ([PendingRestore.setAside]).
     */
    fun discardVerified() {
        verified = null
        permissions = null
        val aside = runCatching { pending.setAside() }.getOrNull() ?: return
        scope.launch(Dispatchers.IO) { FileTrees.delete(aside) }
    }

    /**
     * At startup, off the main thread: deletes what a process that died left behind, the unencrypted
     * database snapshot of a backup that never finished included, and stages set aside but not yet deleted.
     */
    fun cleanUpAfterDeath() {
        scope.launch(Dispatchers.IO) {
            runCatching { sweepScratch() }
            runCatching { pending.sweepDiscarded() }
        }
    }

    /**
     * Deletes backup scratch folders (each holds a plaintext snapshot of the database) left by an earlier
     * process. Only ones from before this process started: a backup running now keeps its own. When that process died
     * while it wrote over an earlier backup, the copy of that one is kept for the user first ([ManualBackup.rescue]).
     */
    private fun sweepScratch() {
        context.cacheDir.listFiles { f -> f.name.startsWith(SCRATCH_PREFIX) && f.lastModified() < processStart }
            // One that couldn't be moved to safety stays for the next start.
            ?.forEach { if (ManualBackup.rescue(it, recovery.dir)) FileTrees.delete(it) }
        recovery.refresh()
    }

    /** When this process's backup manager was made; scratch folders older than this are from a process that died. */
    private val processStart = System.currentTimeMillis()

    /**
     * Restores the verified backup on the next start, all of it or none of it, then restarts the app.
     * The vault, if the backup has it, is staged encrypted and swapped in with the rest (otherwise
     * this phone's keys are kept); nothing current changes before the restart. Refuses while a run is
     * active. Doesn't return on success. [withPermissions]: the user chose to restore what the backup allows
     * without asking too ([BackupPermissions]); otherwise those items get Locus's defaults and tasks are off.
     */
    suspend fun restoreAndRestart(withPermissions: Boolean = false) {
        confirmRestore(withPermissions)
        restart()
    }

    /**
     * Everything [restoreAndRestart] does except the restart: the verified backup is confirmed and
     * applies at the next start of the process. Instrumentation tests call it directly, since a
     * restart would end the test; the orchestrator's next test is that next start (app/src/androidTest).
     */
    suspend fun confirmRestore(withPermissions: Boolean = false) {
        val extracted = verified ?: error("Nothing verified to restore")
        val allowed = checkNotNull(permissions) { "Nothing verified to restore" }
        if (runActive()) throw BackupException(BackupError.RunActive)
        try {
            extracted.vault?.let { secrets.writeVaultFile(it, pending.stagedVault) }
            withContext(Dispatchers.IO) {
                // A backup with keys brings its own whole vault; otherwise this phone's keys stay, each with its address.
                val mine = phone.read(keepsKeys = extracted.vault == null)
                allowed.apply(withPermissions, mine)
                // A backup is a snapshot: what it holds as waiting in Needs you may have run since. It comes back as
                // something to read, never to run (docs/design/needs-you.md).
                restoredProposals.retire(File(pending.staged, BackupArchive.DATABASE_ENTRY))
                // Likewise its trigger cursors: events handled since the backup was made mustn't start runs again.
                restoredTriggers.restart(File(pending.staged, BackupArchive.DATABASE_ENTRY), System.currentTimeMillis(), mine)
                // And its reach-me outbox: results waiting on the phone the backup came from aren't sent from this one.
                restoredOutbox.clear(File(pending.staged, BackupArchive.DATABASE_ENTRY))
                // The backup's permissions and connector approvals were sealed with the key of the
                // phone it came from; seal them with this phone's, or they'd be reset at the next start.
                integrity.sealRestored(File(pending.staged, BackupArchive.SETTINGS_ENTRY), File(pending.staged, BackupArchive.AGENT_HOME))
                // The connectors something was left out of (a backup without keys) or that wait for a review, named once the restore is final.
                pending.noteMissingConnectors(allowed.heldConnectors)
                // Scheduled tasks must not start while files are swapped. They're scheduled again at the
                // next start from whichever database is then in place, restored or (after a rollback) the old one.
                pending.owesReschedule()
                tasks.get().cancelAllScheduled()
                pending.markReady()
            }
            // Whoever restores has a backup: Home doesn't ask them to make their first one.
            reminder.close()
        } catch (e: Exception) {
            // All of it in here: with the caller cancelled, coming back from another dispatcher throws, and nothing after it runs.
            withContext(NonCancellable + Dispatchers.IO) { giveUpRestore(cancelled = e is CancellationException) }
            throw e
        }
    }

    /** After [confirmRestore] failed or was [cancelled]: the next start changes nothing, and the tasks are scheduled again. */
    private fun giveUpRestore(cancelled: Boolean) {
        // The marker first: a stage confirmed but without its keys would be a mix of two phones at the next start.
        if (pending.unconfirm()) {
            pending.stagedVault.delete()
            // The screen was left: nobody is there to try again, and a stage waiting for them holds automatic backups up.
            if (cancelled) discardVerified()
        }
        if (pending.rescheduleOwed()) rescheduleTasks()
    }

    /**
     * Called at startup: after a restore, opens the restored database once. When Room opens it, the previous data
     * kept aside is deleted; when it can't, the next start rolls the restore back ([PendingRestore.confirmDatabase]),
     * unless a later try in this process opens it ([PendingRestore.keepConfirming]). Does nothing on any other start.
     * Returns false at once if the open failed; the later tries run on in the background.
     */
    suspend fun confirmRestoredDatabase(): Boolean = withContext(Dispatchers.IO) {
        // schemaVersion reads through Room's own connection pool (useReaderConnection), so its first connection runs
        // Room's open: the migrations and the schema's identity check, which throw for a database it can't use.
        val opened = confirming.withLock { runCatching { pending.confirmDatabase { database.schemaVersion() } }.getOrDefault(false) }
        if (opened) {
            restoreFinal.update { it + 1 }
        } else {
            scope.launch(Dispatchers.IO) {
                pending.keepConfirming(confirming) { database.schemaVersion() }
                restoreFinal.update { it + 1 }
            }
        }
        opened
    }

    /** One open of the restored database at a time: [confirmRestoredDatabase]'s, each of which counts a try, and the later ones. */
    private val confirming = kotlinx.coroutines.sync.Mutex()

    /**
     * Called at startup when a restore cancelled scheduled tasks and they aren't back yet (whether the
     * restore was applied or rolled back): schedules the tasks in the database now in place. A failure
     * is recorded for [rescheduleFailures] and tried again at the next start.
     */
    fun rescheduleTasks() {
        scope.launch(Dispatchers.IO) {
            try {
                tasks.get().rescheduleAll()
                pending.rescheduled()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = "${e.javaClass.simpleName}: ${e.message.orEmpty()}"
                runCatching { pending.rescheduleFailed(reason) }
                rescheduleFailure.value = reason
            }
        }
    }

    private val rescheduleFailure = MutableStateFlow<String?>(null)

    /**
     * Why scheduled tasks couldn't be set up again after a restore, for a notice: the recorded reason
     * from an earlier start, then any failure in this one. Null when there's nothing to say.
     */
    fun rescheduleFailures(): Flow<String?> = flow {
        emit(pending.rescheduleFailure())
        emitAll(rescheduleFailure.filterNotNull())
    }.flowOn(Dispatchers.IO)

    /** The user has seen the reschedule notice. The tasks are still tried again at the next start. */
    suspend fun dismissRescheduleFailure() = withContext(Dispatchers.IO) {
        rescheduleFailure.value = null
        pending.clearRescheduleFailure()
    }

    /** A restore that didn't finish on an earlier start (rolled back), for a one-time notice; null if none. */
    suspend fun restoreFailure(): RestoreFailure? = withContext(Dispatchers.IO) { pending.failure() }

    /** The user has seen the notice about a restore that didn't finish. */
    suspend fun dismissRestoreFailure() = withContext(Dispatchers.IO) { pending.clearFailure() }

    /** Counts the times a restore became final in this process ([confirmRestoredDatabase]), so its record is read again. */
    private val restoreFinal = MutableStateFlow(0)

    /** The restored connectors missing details a backup without keys left out, once the restore is final ([RestoreNotices]). */
    fun missingConnectors(): Flow<List<String>?> = restoreFinal.map { pending.missingConnectors() }.flowOn(Dispatchers.IO)

    /** The restored connectors that wait for a review because they run a command, once the restore is final ([RestoreNotices]). */
    fun waitingConnectors(): Flow<List<String>?> = restoreFinal.map { pending.waitingConnectors() }.flowOn(Dispatchers.IO)

    /** The user has seen the notice naming them. */
    suspend fun dismissMissingConnectors() = withContext(Dispatchers.IO) { pending.clearMissingConnectors() }

    private companion object {
        /** Each backup's scratch folder in the cache: `backup-<n>`. */
        const val SCRATCH_PREFIX = "backup-"

        /** Under `filesDir`: where an earlier backup is kept if it couldn't be put back after a failed save. */
        const val RECOVERY_DIR = "backup-recovery"
    }

    private fun open(uri: Uri) = context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException("Can't read the chosen file")

    private fun appVersion(): Pair<String, Long> {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
        return (info.versionName ?: "?") to code
    }

    /**
     * Starts the launcher activity in a fresh task, on home, and ends this process; the new process applies
     * the staged restore before anything opens the files.
     */
    private fun restart() {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val component = launch?.component
        if (component != null) context.startActivity(OpenChatLink.markHome(Intent.makeRestartActivityTask(component)))
        Runtime.getRuntime().exit(0)
    }
}
