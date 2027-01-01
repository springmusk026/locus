package dev.locus.core.backup

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import androidx.datastore.core.DataStore
import androidx.datastore.core.Serializer
import com.google.crypto.tink.Aead
import com.google.crypto.tink.subtle.AesGcmJce
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.ConnectorSeal
import dev.locus.core.agent.home.InstructionSeal
import dev.locus.core.data.integrity.PolicyIntegrity
import dev.locus.core.data.mcp.ConnectorKeyOrigins
import dev.locus.core.data.network.NetworkSettingsRepository
import dev.locus.core.data.restore.RestoreFiles
import dev.locus.core.data.tasks.TaskRepository
import dev.locus.core.data.tasks.TaskWork
import dev.locus.core.database.DatabaseBackup
import dev.locus.core.database.ProjectDao
import dev.locus.core.database.ProjectEntity
import dev.locus.core.datastore.AutoBackupStore
import dev.locus.core.datastore.DataStoreFiles
import dev.locus.core.datastore.DiagnosticsLog
import dev.locus.core.datastore.EndpointIntegrityKey
import dev.locus.core.datastore.InstructionIntegrityKey
import dev.locus.core.datastore.IntegrityAlert
import dev.locus.core.datastore.IntegrityAlerts
import dev.locus.core.datastore.KeystoreHmacKey
import dev.locus.core.datastore.KeystoreIntegrityKey
import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.VaultAccess
import dev.locus.core.model.AppSettings
import dev.locus.core.model.AutoBackupSettings
import dev.locus.core.model.IntegrityKey
import dev.locus.core.testing.FakeTaskWork
import dev.locus.core.testing.InMemoryDataStore
import dev.locus.core.testing.RoomFile
import dev.locus.core.testing.Steps
import dev.locus.core.testing.Stop
import dev.locus.core.testing.TestContext
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.io.FileNotFoundException
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/** Thrown where the process died ([Stop.KILLED]): what the old process still does no longer matters, its disk was copied. */
internal class ProcessDied : Error("process died")

/** [block], a change on the disk, as the step [name]: a full disk fails it with Android's own message. */
internal fun <T> Steps.disk(name: String, block: () -> T): T {
    var result: Result<T>? = null
    try {
        file(name) { result = runCatching(block) }
    } catch (e: IOException) {
        throw IOException("write failed: ENOSPC (No space left on device)", e)
    }
    return (result ?: throw ProcessDied()).getOrThrow()
}

/** A moment between two writes the test can't wrap: the next one fails, or never happens. */
internal fun Steps.moment(name: String) = disk(name) {}

/** What outlives a process: the folder with every file, WorkManager's schedules, and the automatic backups' settings. */
internal class PhoneDisk(val root: File, val scheduled: Set<String> = emptySet(), val auto: AutoBackupSettings = AutoBackupSettings()) {
    /** A copy to work on, with the files' times (a sweep goes by them). */
    fun copy(): PhoneDisk = PhoneDisk(Files.createTempDirectory("locus-phone").toFile().also { copyTree(root, it) }, scheduled, auto)

    fun delete() {
        root.deleteRecursively()
    }

    private fun copyTree(from: File, to: File) {
        from.walkTopDown().forEach { f ->
            val target = File(to, f.relativeTo(from).path)
            if (f.isDirectory) target.mkdirs() else Files.copy(f.toPath(), target.toPath(), StandardCopyOption.COPY_ATTRIBUTES, StandardCopyOption.REPLACE_EXISTING)
        }
        // Last, since filling a folder changes its time. A second in the past: the next process only sweeps older folders.
        to.walkBottomUp().filter { it.isDirectory }.forEach { it.setLastModified(System.currentTimeMillis() - 1_000) }
    }
}

/**
 * One process of the app over [disk], with everything a backup and a restore touch as the app has it: the real
 * [BackupManager], Room in a file, the settings and the vault in their own files and formats, agent-home with its seals,
 * the tasks' schedules. The Keystore's keys ([owner]: another phone has others) and WorkManager stand in memory.
 *
 * [start] is what the app does as it starts. [steps] stop it at a change on the disk; when it dies, [end] gives the disk
 * as it was at that moment. [idle] answers "is a run going?".
 */
internal class BackupPhone(
    private val disk: PhoneDisk,
    private val idle: TestGraph,
    val steps: Steps = Steps(),
    private val owner: String = "this phone",
    private val vaultKey: VaultAccess = VaultAccess.AlwaysOpen,
) : AutoCloseable {
    val root: File get() = disk.root

    /** Errors the application scope caught, the simulated death left out. */
    val escaped: MutableList<Throwable> = CopyOnWriteArrayList()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> if (e !is ProcessDied) escaped += e })
    val context: Context = PhoneContext(TestContext(root))

    /** The file the user picks for a manual backup. */
    val picked = File(root, "picked/my.locusbackup").apply { parentFile!!.mkdirs() }
    val pickedUri: Uri = Uri.parse("content://$AUTHORITY/document/my.locusbackup")

    /** Seals and the vault's file are written by the app all the time; they are steps only while a restore stages them. */
    @Volatile private var staging = false

    private var left: PhoneDisk? = null
    lateinit var room: RoomFile
        private set
    private val work = Schedules(FakeTaskWork(), disk.scheduled)
    private val autoData = InMemoryDataStore(disk.auto)
    val auto = AutoBackupStore(CountedSettings(autoData))
    private val alerts = IntegrityAlerts()
    lateinit var settings: DataStore<AppSettings>
        private set
    lateinit var vault: SecretStore
        private set
    lateinit var home: AgentHome
        private set
    lateinit var tasks: TaskRepository
        private set
    private lateinit var integrity: PolicyIntegrity
    lateinit var manager: BackupManager
        private set

    init {
        steps.onKill = { left = leave() }
        PickedFile.register(this)
    }

    private fun leave() = PhoneDisk(root, work.waiting, autoData.value).copy()

    /** `LocusStartup.beforeProviders`, the app's stores, then `LocusStartup.afterInjection`, one after the other. */
    suspend fun start() {
        val pending = PendingRestore.forApp(context).counted()
        pending.apply()
        val rescheduleTasks = pending.rescheduleOwed()
        build()
        manager.confirmRestoredDatabase()
        if (rescheduleTasks) finished { manager.rescheduleTasks() }
        finished { manager.cleanUpAfterDeath() }
        checkSeals()
    }

    private fun build() {
        room = RoomFile(context, context.getDatabasePath(DatabaseBackup.NAME), Dispatchers.IO)
        val key = KeystoreIntegrityKey().held("policy")
        val endpoints = EndpointIntegrityKey().held("endpoints")
        val instructions = InstructionIntegrityKey().held("instructions")
        val log = DiagnosticsLog.forApp(context)
        settings = stores("settings", context, log, key, endpoints, alerts)
        val format = vaultFormat()
        vault = SecretStore(stores("secrets", context, format, log), format, vaultKey)
        home = AgentHome(
            File(context.filesDir, PendingRestore.AGENT_HOME_DIR),
            connectorSeal = ConnectorSeal(key) { alerts.report(IntegrityAlert.Connectors(it)) },
            instructionSeal = InstructionSeal(instructions) { set, names -> alerts.report(IntegrityAlert.Skills(names.map { "$set $it" })) },
        )
        integrity = PolicyIntegrity(settings, home, alerts, key, endpoints, instructions, scope)
        tasks = TaskRepository(room.daos.scheduledTaskDao, room.daos.triggerEventDao, work, vault)
        manager = BackupManager(
            context, room.backup, vault, { idle.runner }, { tasks }, scope, integrity, CountedProjects(room.daos.projectDao), BackupReminder(auto),
            ThisPhoneReader(vault, home, ConnectorKeyOrigins(vault, home), NetworkSettingsRepository(context, settings, vault), integrity) { tasks },
        )
        val field = BackupManager::class.java.getDeclaredField("pending").apply { isAccessible = true }
        field.set(manager, (field.get(manager) as PendingRestore).counted())
        // Linux stamps a new folder with a clock a few milliseconds behind: a backup made this soon after the start
        // would sweep its own. The copies of a dead process's folders are a second old (PhoneDisk).
        BackupManager::class.java.getDeclaredField("processStart").apply { isAccessible = true }.setLong(manager, System.currentTimeMillis() - 500)
    }

    /** Seals the settings and agent-home put on the disk from outside, as this phone's own. Before [start], in a process of its own. */
    suspend fun sealAll() {
        build()
        integrity.sealRestored(DataStoreFiles.file(context, DataStoreFiles.SETTINGS), home.dir)
    }

    /** As `PolicyIntegrity.checkAtStart`: whatever isn't sealed by this phone is held back, and [sealAlerts] says so. */
    private suspend fun checkSeals() {
        settings.data.first()
        home.connectors()
        home.skills()
        home.agents()
        home.personaChanges()
    }

    val sealAlerts: List<IntegrityAlert> get() = alerts.alerts.value

    /** [block], then everything it started on the application scope. */
    suspend fun finished(block: suspend () -> Unit) {
        val before = scope.coroutineContext.job.children.toSet()
        block()
        (scope.coroutineContext.job.children.toSet() - before).joinAll()
    }

    /** [work] as the user starts it, which they can cancel: how it ended, and what it left running done. */
    suspend fun <T> asked(work: suspend BackupPhone.() -> T): Result<T> {
        var result: Result<T>? = null
        finished {
            result = supervisorScope {
                val job = async { work() }
                steps.onCancel = { job.cancel() }
                runCatching { job.await() }
            }
        }
        return checkNotNull(result)
    }

    /** Settings → Backup & restore → Back up now. Every third piece written is a step: they all go to the cache. */
    suspend fun backUp(options: BackupOptions = EVERYTHING): BackupManifest {
        var pieces = 0
        return manager.backup(pickedUri, password(), options) { _, _ -> if (pieces++ % 3 == 0) steps.moment("backup written to the cache") }
    }

    /** Settings → Backup & restore → Restore, up to the preview. Every fortieth piece unpacked is a step: they are hundreds, all into the stage. */
    suspend fun check(file: File, pw: CharArray = password()): BackupManifest {
        var pieces = 0
        return manager.verify(Uri.fromFile(file), pw) { _, _ -> if (pieces++ % 40 == 0) steps.moment("backup unpacked") }
    }

    /** Restore pressed in the preview, without the restart at its end. [withPermissions]: "Also restore these permissions" is on. */
    suspend fun confirm(withPermissions: Boolean = false) {
        staging = true
        try {
            manager.confirmRestore(withPermissions)
        } finally {
            staging = false
        }
    }

    /** The preview closed without restoring. */
    suspend fun leavePreview() = finished { manager.discardVerified() }

    suspend fun putInVault(entries: Map<String, String>) = entries.forEach { (name, value) -> vault.put(name, value) }

    /** Why the tasks couldn't be scheduled again, as the notice says it. */
    suspend fun rescheduleProblem(): String? = withTimeoutOrNull(100) { manager.rescheduleFailures().filterNotNull().first() }

    suspend fun scheduleTasks() = tasks.rescheduleAll()

    /** Everything the user has on the phone, for comparing. */
    suspend fun contents(): PhoneContents = PhoneContents(
        tables = tablesOf(context.getDatabasePath(DatabaseBackup.NAME)),
        settings = settings.data.first(),
        vault = vault.exportAll(),
        agentHome = filesOf(home.dir),
        workspace = filesOf(File(context.filesDir, PendingRestore.WORKSPACE_DIR)),
        beside = filesOf(File(context.filesDir, RestoreFiles.REMOTE_SYNC_DIR)) +
            listOf(RestoreFiles.STAGED_DELETES_FILE, RestoreFiles.RUN_CHATS_CHECKED_FILE)
                .map { File(context.noBackupFilesDir, it) }.filter { it.exists() }.associate { it.name to it.readText() },
        scheduled = work.waiting,
    )

    /** What a stopped backup or restore may leave until the next start, and never after it. */
    fun leftovers(): List<String> = root.walkTopDown().filter { f ->
        val top = f.parentFile
        (top == context.cacheDir && f.name.startsWith("backup-")) || (top == context.noBackupFilesDir && f.name.startsWith("restore")) ||
            f.name.endsWith(PendingRestore.OLD_SUFFIX)
    }.map { it.relativeTo(root).path }.toList()

    /** The process ends now, unless it died before: its disk. */
    fun end(): PhoneDisk {
        steps.kill()
        return checkNotNull(left)
    }

    override fun close() {
        scope.cancel()
        if (::room.isInitialized) room.close()
    }

    private fun PendingRestore.counted() = PendingRestore(
        root, database, settings, agentHome, workspace, vault, failureFile, rescheduleFile, remoteSync, stagedDeletes, runChatsChecked, missingFile, CountedFs(),
    )

    /** Each change a restore makes, as a step. A write is two: the temporary file, then its rename. */
    private inner class CountedFs : RestoreFs() {
        override fun rename(from: File, to: File) = steps.disk("${from.name} moved to ${to.name}") { super.rename(from, to) }
        override fun copy(from: File, to: File) = steps.disk("${from.name} copied to ${to.name}") { super.copy(from, to) }
        override fun delete(file: File) = steps.disk("${file.name} deleted") { super.delete(file) }
        override fun replace(from: File, to: File) = steps.disk("${from.name} put over ${to.name}") { super.replace(from, to) }
        override fun write(file: File, text: String) {
            steps.moment("${file.name} written")
            super.write(file, text)
        }
    }

    private inner class CountedProjects(private val real: ProjectDao) : ProjectDao by real {
        /** Read once the snapshot is made and cleaned, before the archive is opened. */
        override suspend fun all(): List<ProjectEntity> = steps.moment("database copied").let { real.all() }
    }

    private inner class CountedSettings(private val real: DataStore<AutoBackupSettings>) : DataStore<AutoBackupSettings> by real {
        override suspend fun updateData(transform: suspend (t: AutoBackupSettings) -> AutoBackupSettings): AutoBackupSettings {
            steps.moment("automatic backup settings")
            return real.updateData(transform)
        }
    }

    /** WorkManager: what waits there outlives the process. */
    private inner class Schedules(private val real: FakeTaskWork, before: Set<String>) : TaskWork by real {
        private val earlier = before.toMutableSet()
        val waiting: Set<String> get() = synchronized(real) { earlier + real.scheduled.keys + real.watched.keys }

        override fun cancelAllWork(forgetTimesExcept: Set<String>?) = steps.disk("schedules cancelled") {
            synchronized(real) {
                earlier.clear()
                real.cancelAllWork(forgetTimesExcept)
            }
        }

        override fun schedule(taskId: String, intervalMinutes: Long, conditions: dev.locus.core.model.TaskConditions, initialDelayMillis: Long, timeOfDay: Int?) =
            steps.disk("task scheduled") { synchronized(real) { real.schedule(taskId, intervalMinutes, conditions, initialDelayMillis, timeOfDay) } }

        override fun watch(taskId: String, needsNetwork: Boolean) = steps.disk("trigger watched") { synchronized(real) { real.watch(taskId, needsNetwork) } }
    }

    /** This key as the Keystore holds it, without a Keystore: [KeystoreHmacKey]'s own code over a fixed key. */
    private fun <T : KeystoreHmacKey> T.held(name: String): T = apply {
        val secret = SecretKeySpec(MessageDigest.getInstance("SHA-256").digest("$owner $name".encodeToByteArray()), "HmacSHA256")
        val type = Class.forName("dev.locus.core.datastore.HmacKeystore")
        val keystore = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            when (method.name) {
                "get" -> secret
                "contains" -> true
                "mac" -> {
                    // Right before the seal of a restored file is written.
                    if (staging) steps.moment("$name sealed")
                    Mac.getInstance("HmacSHA256").apply { init(args[0] as SecretKey) }.doFinal(args[1] as ByteArray)
                }
                else -> error("The key is there: ${method.name}")
            }
        }
        KeystoreHmacKey::class.java.getDeclaredField("keystore").apply { isAccessible = true }.set(this, keystore)
    }

    /** The vault file's own format (`DataStoreModule.secretsFormat`) under this phone's key. */
    @Suppress("UNCHECKED_CAST")
    private fun vaultFormat(): Serializer<Map<String, String>> {
        val aead: Aead = AesGcmJce(MessageDigest.getInstance("SHA-256").digest("$owner vault".encodeToByteArray()))
        val real = Class.forName("dev.locus.core.datastore.VaultFormat").constructors.first { it.parameterCount == 1 }.newInstance({ aead }) as Serializer<Map<String, String>>
        return object : Serializer<Map<String, String>> by real {
            override suspend fun writeTo(t: Map<String, String>, output: OutputStream) {
                if (staging) steps.moment("vault staged")
                real.writeTo(t, output)
                if (staging) steps.moment("vault staged, not checked")
            }
        }
    }

    /** One of the app's own DataStores, from `DataStoreModule` (internal to core:datastore). */
    @Suppress("UNCHECKED_CAST")
    private fun <T> stores(name: String, vararg args: Any): DataStore<T> {
        val module = Class.forName("dev.locus.core.datastore.DataStoreModule")
        return module.methods.single { it.name == name && it.parameterCount == args.size }.invoke(module.getField("INSTANCE").get(null), *args) as DataStore<T>
    }

    private class PhoneContext(private val files: TestContext) : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files.filesDir
        override fun getCacheDir(): File = files.cacheDir
        override fun getNoBackupFilesDir(): File = files.noBackupFilesDir
        override fun getDatabasePath(name: String): File = files.getDatabasePath(name)
    }

    /** The document provider behind the save dialog's file, for the phone made last. */
    class PickedFile : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

        /** No size: Locus reads the file to know what it holds. */
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null

        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
            val phone = checkNotNull(phone)
            if (method == "android:deleteDocument") phone.steps.disk("picked file deleted") { phone.picked.delete() }
            return Bundle()
        }

        companion object {
            private var phone: BackupPhone? = null

            fun register(phone: BackupPhone) {
                this.phone = phone
                Robolectric.buildContentProvider(PickedFile::class.java).create(AUTHORITY)
                val resolver = shadowOf(RuntimeEnvironment.getApplication().contentResolver)
                resolver.registerInputStreamSupplier(phone.pickedUri) { if (phone.picked.isFile) phone.picked.inputStream() else throw FileNotFoundException("deleted") }
                resolver.registerOutputStreamSupplier(phone.pickedUri) { phone.steps.disk("picked file emptied") { phone.picked.outputStream() }.counted(phone.steps, "picked file") }
            }
        }
    }

    companion object {
        const val AUTHORITY = "dev.locus.test.picked"
        val EVERYTHING = BackupOptions(includeWorkspace = true, includeVault = true)

        fun password() = "a long backup password".toCharArray()
    }
}

/** Every write is two steps, so a file can end up half written. */
internal fun OutputStream.counted(steps: Steps, name: String): OutputStream = object : FilterOutputStream(this) {
    override fun write(b: ByteArray, off: Int, len: Int) {
        val half = len / 2
        steps.disk("$name half written") { out.write(b, off, half) }
        steps.disk("$name written") { out.write(b, off + half, len - half) }
    }
}
