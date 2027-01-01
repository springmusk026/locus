package dev.locus.core.data.remote

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.agent.ChatScope
import dev.locus.core.agent.SecretScrubber
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.UntrustedContent
import dev.locus.core.agent.tools.FileChange
import dev.locus.core.agent.tools.LeftState
import dev.locus.core.agent.tools.RemoteBackend
import dev.locus.core.agent.tools.RemoteJobs
import dev.locus.core.agent.tools.RemoteRun
import dev.locus.core.agent.tools.RemoteTarget
import dev.locus.core.agent.tools.RemoteText
import dev.locus.core.agent.tools.TrashEntry
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.valuesToSend
import dev.locus.core.remote.LocalScan
import dev.locus.core.remote.NoMachine
import dev.locus.core.remote.PhoneChangedException
import dev.locus.core.remote.ProjectSyncStores
import dev.locus.core.remote.PulledChange
import dev.locus.core.remote.RemoteFs
import dev.locus.core.remote.RemoteJobLog
import dev.locus.core.remote.RemoteSync
import dev.locus.core.remote.SftpFs
import dev.locus.core.remote.SshService
import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.ProjectRemote
import dev.locus.core.model.SshHost
import dev.locus.core.model.runCatchingCancellable
import dev.locus.core.remote.SyncConflict
import dev.locus.core.remote.SyncConflicts
import dev.locus.core.remote.SyncJournal
import dev.locus.core.remote.SyncNotes
import dev.locus.core.remote.SyncReport
import dev.locus.core.remote.SyncRules
import dev.locus.core.remote.SyncState
import dev.locus.core.remote.SyncStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.sshlib.SftpResult
import org.connectbot.sshlib.SshClient
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** What a project's machine is doing for the chat's status chip. */
enum class RemoteActivity { SYNCING, RUNNING }

/** What linking a project to a machine would copy, shown before anything is copied. */
data class LinkPreview(
    val alias: String,
    /** The cleaned absolute folder on the machine. */
    val folder: String,
    val folderExists: Boolean,
    /** Files that would be copied to the machine, and their total size. */
    val upload: List<String>,
    val uploadBytes: Long,
    /** Files already on the machine that the phone doesn't have: they'd be copied to the phone. */
    val download: List<String>,
    /** Secret files (by name, or holding a vault value): never copied. */
    val secrets: List<String>,
    /** Folders that stay where they are (git, dependencies, builds, `.locusignore`). */
    val stays: List<String>,
    val tooLarge: List<String>,
)

/**
 * Remote execution for projects linked to one of the user's SSH machines (docs/design/remote-execution.md).
 * Owns the sync (SFTP, incremental, three-way against the last agreed state), the detached jobs
 * commands run as, following their logs across reconnects, and bringing changes back with change
 * tracking. Every connection goes through [SshService], so host keys are pinned and key, password and
 * keyless logins work the same as for ssh_exec.
 */
@Singleton
class RemoteExecution @Inject constructor(
    private val settings: SettingsRepository,
    private val ssh: SshService,
    private val workspace: Workspace,
    private val changes: dev.locus.core.data.repository.ChangeRepository,
    private val vault: SecretStore,
    @ApplicationContext context: Context,
) : RemoteBackend {
    private val stateDir = File(context.filesDir, dev.locus.core.data.backup.PendingRestore.REMOTE_SYNC_DIR)
    private val tmpRoot = File(context.cacheDir, "remote-sync")
    private val locks = ConcurrentHashMap<String, Mutex>()

    /** Where followed jobs' logs are kept while they're read ([RemoteJobLog]); what an earlier process left there goes first. */
    private val logs: File by lazy { File(tmpRoot, "logs").also { dev.locus.core.model.FileTrees.delete(it) } }

    /** A new file in [logs]. The cache can be cleared at any time, so the folder is made for each one, and marked as in use. */
    private fun newLog(id: String): File {
        logs.mkdirs()
        // Clearing caches goes by this folder's time (StorageMeter), which a file two levels down doesn't change.
        tmpRoot.setLastModified(System.currentTimeMillis())
        return File.createTempFile(id, ".log", logs)
    }

    /**
     * Marks [tmpRoot] as in use again when it's been [MARK_AGAIN_MS]: clearing caches leaves what was touched in the last
     * ten minutes, and a command can run for longer.
     */
    private fun keepInUse() {
        val now = System.currentTimeMillis()
        if (now - tmpRoot.lastModified() >= MARK_AGAIN_MS) tmpRoot.setLastModified(now)
    }

    /** How often a running job is checked. Tests shorten it. */
    internal var pollMs = 1_000L

    /** How long a service just started may take to fail before it counts as running. Tests shorten it. */
    internal var settleMs = SERVICE_SETTLE_MS

    /** How long to wait before reconnecting after the connection dropped mid-wait. */
    internal var reconnectMs = 3_000L

    private val _activity = MutableStateFlow<Map<String, RemoteActivity>>(emptyMap())

    /** Per project id: syncing or running right now. Absent when idle. */
    val activity: StateFlow<Map<String, RemoteActivity>> = _activity.asStateFlow()

    private val syncConflicts = SyncConflicts(stateDir)

    /** Per project id: files that changed on both sides, until the user dismisses them. */
    val conflicts: StateFlow<Map<String, SyncConflict>> get() = syncConflicts.flow

    /** The user has seen [projectId]'s conflicts. */
    suspend fun dismissConflicts(projectId: String) {
        withContext(Dispatchers.IO) { syncConflicts.dismiss(projectId) }
    }

    // ---------------------------------------------------------------------------------------------
    // Linking (the project editor)
    // ---------------------------------------------------------------------------------------------

    /** The login user's home on [hostId], to offer and check the remote folder. */
    suspend fun home(hostId: String): String = ssh.withClient(hostId) { client, host -> homeOf(client, host) }

    /** What linking [projectFolder] to [rawFolder] on [hostId] would copy. Nothing is changed. */
    suspend fun preview(projectFolder: String, hostId: String, rawFolder: String): LinkPreview = withContext(Dispatchers.IO) {
        val secrets = vault.valuesToSend()
        ssh.withClient(hostId) { client, host ->
            val fs = sftp(client, host)
            val home = homeOf(client, host)
            val folder = ProjectRemote.cleanFolder(rawFolder, home)
                ?: throw ToolException("Use an absolute folder on ${host.alias}, like ~/locus/app; not / or your home folder itself.")
            val sync = syncer(fs, projectFolder, folder, secrets)
            val local = sync.scanLocal()
            val contentSecrets = local.files.filter { (path, _) ->
                sync.local(path)?.let { f -> java.nio.file.Files.newInputStream(f.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS).use { SyncRules.containsSecret(it, secrets) } } ?: false
            }.keys
            val upload = local.files.keys - contentSecrets
            val remote = sync.scanRemote().files
            LinkPreview(
                host.alias, folder, remote != null,
                upload.toList(), upload.sumOf { local.files.getValue(it).size },
                remote.orEmpty().keys.filter { it !in local.files }.toList(),
                local.secrets + contentSecrets, local.stays, local.tooLarge,
            )
        }
    }

    /**
     * Links the project to [folder] on [hostId] and does the first sync both ways: the user saw it in
     * [preview] and confirmed. [onProgress] gets files done and the total, for the sheet.
     *
     * Until it succeeds, the state of the machine the project is linked to now stays as it was: a link to another
     * machine or folder works on a state of its own ([ProjectSyncStores.link]). A link that is cut off and tried again
     * goes on from what the first try copied.
     */
    suspend fun link(projectId: String, projectFolder: String, hostId: String, folder: String, onProgress: (Int, Int) -> Unit = { _, _ -> }): SyncReport = withContext(Dispatchers.IO) {
        val target = RemoteTarget(projectId, hostId, aliasOf(hostId), folder, projectFolder)
        val stores = stores(projectId)
        // Before anything is made on the machine: without them nothing can be checked, so nothing goes.
        val secrets = vault.valuesToSend()
        val (report, store) = busy(projectId, RemoteActivity.SYNCING) {
            ssh.withClient(hostId) { client, host ->
                val fs = sftp(client, host)
                fs.mkdirs(folder)
                lock(projectId) { linkSync(fs, target, stores, secrets, onProgress) }
            }
        }
        // Saved only once the first copy went through; sealed with the permissions. Only then is its state the project's.
        settings.setProjectRemote(projectId, ProjectRemote(hostId, folder, System.currentTimeMillis()))
        if (store === stores.link) lock(projectId) { stores.promoteLink() }
        report
    }

    /**
     * One sync of project [projectId] ([projectFolder] on the phone) with the machine it's linked to, for a coding agent's
     * chat that goes on there ([up]) or comes back: the sync commands run around them make, by the same rules.
     */
    suspend fun syncOnce(projectId: String, projectFolder: String, up: Boolean): SyncReport = withContext(Dispatchers.IO) {
        val remote = settings.current().projectRemotes[projectId] ?: throw ToolException("The project isn't linked to a machine any more.")
        val target = RemoteTarget(projectId, remote.hostId, aliasOf(remote.hostId), remote.folder, projectFolder)
        busy(projectId, RemoteActivity.SYNCING) {
            ssh.withClient(remote.hostId) { client, host ->
                val fs = sftp(client, host)
                lock(projectId) { if (up) syncUp(fs, target) else syncDown(fs, target, null, "") }
            }
        }
    }

    /** What a sync of [projectFolder] would leave on the phone, by name only: nothing connects. */
    suspend fun staysOnPhone(projectFolder: String): LocalScan = withContext(Dispatchers.IO) {
        val root = localRoot(projectFolder)
        val ignore = File(root, SyncRules.IGNORE_FILE).takeIf { it.isFile }?.readText()
        RemoteSync(NoMachine, root, "", SyncRules(ignore), emptyList(), tmpRoot, workspace.base).scanLocal()
    }

    /** Commands run on the phone again. Files on the machine stay there. */
    suspend fun unlink(projectId: String) {
        settings.setProjectRemote(projectId, null)
        withContext(Dispatchers.IO) {
            lock(projectId) {
                stores(projectId).delete()
                syncConflicts.remove(projectId)
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // RemoteBackend (run_command, services, verification)
    // ---------------------------------------------------------------------------------------------

    override suspend fun target(): RemoteTarget? {
        val scope = ChatScope.current() ?: return null
        val s = settings.current()
        val remote = s.projectRemotes[scope.projectId] ?: return null
        val host = s.sshHosts.firstOrNull { it.id == remote.hostId }
            ?: throw ToolException(
                "This project is set to run commands on an SSH machine that has since been removed, so nothing ran. Ask the user to choose " +
                    "this phone or another machine in the project's settings (Where commands run).",
            )
        return RemoteTarget(scope.projectId, host.id, host.alias, remote.folder, scope.folder)
    }

    override suspend fun run(target: RemoteTarget, command: String, cwd: String, timeoutMs: Long, saveFullOutputTo: File?): RemoteRun = withContext(Dispatchers.IO) {
        val ctx = currentCoroutineContext()[ToolCallContext]
        val id = jobId(target, "rc", hash("$cwd\n$command").take(10))
        // Built before anything is synced or started, so a refused folder changes nothing.
        val script = script(target.folder, target.alias, cwd, command)
        val started = System.nanoTime()
        val deadline = System.currentTimeMillis() + timeoutMs
        val log = RemoteJobLog(newLog(id))
        try {
            // Sync up and start, or find the same command still running (or finished but not yet reported).
            val (upReport, startProbe) = busy(target.projectId, RemoteActivity.SYNCING) {
                ssh.withClient(target.hostId) { client, host ->
                    val fs = sftp(client, host)
                    val up = lock(target.projectId) { syncUp(fs, target) }
                    val before = probe(client, host, id)
                    if (before.running || (before.done && !before.seen)) return@withClient up to before
                    val reply = ssh.execOn(client, host, RemoteJobs.start(id, script), 30_000)
                    if (!reply.startsWith("Exit code 0.")) throw ToolException("Couldn't start the command on ${host.alias}: ${reply.substringAfter('\n')}")
                    up to null
                }
            }
            val attached = startProbe != null
            val end = try {
                busy(target.projectId, RemoteActivity.RUNNING) { follow(target, id, deadline, log) }
            } catch (e: CancellationException) {
                // The user stopped the task: stop the command on the machine too.
                withContext(NonCancellable) { withTimeoutOrNull(15_000) { runCatching { ssh.exec(target.hostId, RemoteJobs.stop(id), 10_000) } } }
                throw e
            }
            val scrubber = SecretScrubber(vaultValues())
            if (!end.done && !end.running) {
                // Its runner is gone without an exit code: killed, or the machine restarted. Not "still running".
                throw ToolException(
                    "The command stopped on ${target.alias} without finishing (killed, or the machine restarted), so it has no exit code. Job $id.\n" +
                        untrusted(log.shown(scrubber::scrub).text),
                )
            }
            if (!end.done) {
                val note = important(target, upReport, null, "The command is running") + upNote(upReport)
                return@withContext RemoteRun(null, log.shown(scrubber::scrub).text, stillRunning = true, jobId = id, durationMs = null, syncNote = note, attached = attached)
            }
            val down = busy(target.projectId, RemoteActivity.SYNCING) {
                ssh.withClient(target.hostId) { client, host ->
                    val report = lock(target.projectId) { syncDown(sftp(client, host), target, ctx, "run_command") }
                    ssh.execOn(client, host, RemoteJobs.markSeen(id), 30_000)
                    report
                }
            }
            val duration = when {
                !attached -> (System.nanoTime() - started) / 1_000_000
                startProbe?.running == true && end.startedAt > 0 -> (end.now - end.startedAt) * 1000
                else -> null
            }
            val shown = log.shown(scrubber::scrub)
            // Null when the spool is gone (the cache was cleared meanwhile): the command still ran, and what's shown is in memory.
            val whole = if (shown.cut && saveFullOutputTo != null) log.spooled(scrubber::scrub) else null
            val saved = saveFullOutputTo?.takeIf { whole != null }
            // In /workspace, where Linux can leave a link at the name: replaced, never written through.
            if (saved != null && whole != null) dev.locus.core.model.FileTrees.writeReplacing(workspace.base, saved, whole)
            RemoteRun(
                end.exitCode, shown.text, stillRunning = false, jobId = id, durationMs = duration,
                syncNote = important(target, upReport, down, "The command ran") + upNote(upReport) + " " +
                    downNote(down.copy(blocked = down.blocked - upReport.blocked.toSet()), target),
                attached = attached,
                savedTo = saved, savedBytes = saved?.length() ?: 0, savedCapped = log.capped,
            )
        } finally {
            log.close()
        }
    }

    override suspend fun startService(target: RemoteTarget, name: String, command: String, cwd: String): RemoteText = withContext(Dispatchers.IO) {
        val id = serviceId(target, name)
        val script = script(target.folder, target.alias, cwd, command)
        val (up, probe) = busy(target.projectId, RemoteActivity.SYNCING) {
            ssh.withClient(target.hostId) { client, host ->
                val up = lock(target.projectId) { syncUp(sftp(client, host), target) }
                // Starting a service with an existing name restarts it, as on the phone.
                if (probe(client, host, id).running) ssh.execOn(client, host, RemoteJobs.stop(id), 30_000)
                val reply = ssh.execOn(client, host, RemoteJobs.start(id, script), 30_000)
                if (!reply.startsWith("Exit code 0.")) throw ToolException("Couldn't start “$name” on ${host.alias}: ${reply.substringAfter('\n')}")
                delay(settleMs)
                up to probe(client, host, id)
            }
        }
        val tail = tail(target, id, probe.home, 1_500)
        val note = "[On ${target.alias} in ${target.folder}, not on the phone. ${important(target, up, null, "The service runs")}${upNote(up)}]"
        if (probe.running) {
            RemoteText(
                "Service “$name” is running on ${target.alias} as job $id. It keeps running there until stopped, also while the phone sleeps or Locus is closed. " +
                    "It listens on ${target.alias}, not on the phone, so http://localhost in the browser won't reach it; check it with run_command (e.g. curl), " +
                    "and read its output with linux_service_log.\n$note\n" + untrusted(tail),
            )
        } else {
            RemoteText("Service “$name” exited right away on ${target.alias} (exit code ${probe.exitCode}).\n$note\n" + untrusted(tail), isError = true)
        }
    }

    override suspend fun serviceLog(target: RemoteTarget, name: String, lines: Int, filter: Regex?): RemoteText = withContext(Dispatchers.IO) {
        val id = resolveJob(target, name)
        val (probe, synced) = ssh.withClient(target.hostId) { client, host ->
            // SFTP first, in every connection: sshlib can't open it once an exec channel has closed.
            val fs = sftp(client, host)
            val p = probe(client, host, id)
            if (p.state == "none") return@withClient p to null
            val synced = if (p.done && !p.seen) {
                busy(target.projectId, RemoteActivity.SYNCING) {
                    lock(target.projectId) { syncDown(fs, target, currentCoroutineContext()[ToolCallContext], "linux_service_log") }
                }.also { ssh.execOn(client, host, RemoteJobs.markSeen(id), 30_000) }
            } else {
                null
            }
            p to synced
        }
        if (probe.state == "none") {
            val known = listJobs(target).joinToString { it.first }.ifEmpty { "none have been started" }
            return@withContext RemoteText("No service or job “$name” on ${target.alias}. Known: $known.", isError = true)
        }
        val text = tail(target, id, probe.home, LOG_WINDOW)
        val picked = lastLines(text, lines, filter)
        val state = when (probe.state) {
            "running" -> "running"
            "done" -> "finished, exit code ${probe.exitCode}"
            else -> "stopped without finishing (killed, or the machine restarted)"
        }
        val sync = synced?.let { " " + important(target, null, it, "") + downNote(it, target) }.orEmpty()
        RemoteText("$name on ${target.alias} ($state).$sync\n" + untrusted(picked))
    }

    override suspend fun stopService(target: RemoteTarget, name: String): RemoteText = withContext(Dispatchers.IO) {
        val id = resolveJob(target, name)
        val (text, down) = ssh.withClient(target.hostId) { client, host ->
            val fs = sftp(client, host)
            val out = ssh.execOn(client, host, RemoteJobs.stop(id), 30_000).substringAfter('\n').trim()
            val down = busy(target.projectId, RemoteActivity.SYNCING) {
                lock(target.projectId) { syncDown(fs, target, currentCoroutineContext()[ToolCallContext], "linux_service_stop") }
            }
            out to down
        }
        val note = important(target, null, down, "") + downNote(down, target)
        when (text) {
            "stopped" -> RemoteText("Stopped “$name” on ${target.alias}. $note")
            "already finished" -> RemoteText("“$name” had already finished on ${target.alias}. $note")
            else -> RemoteText("No running service “$name” on ${target.alias}. $note", isError = true)
        }
    }

    override suspend fun listServices(target: RemoteTarget): RemoteText = withContext(Dispatchers.IO) {
        val jobs = listJobs(target)
        if (jobs.isEmpty()) return@withContext RemoteText("No background services or jobs on ${target.alias} for this project.")
        RemoteText("On ${target.alias} (this project runs its commands there):\n" + jobs.joinToString("\n") { (name, state) -> "$name ($state)" })
    }

    // ---------------------------------------------------------------------------------------------
    // Jobs
    // ---------------------------------------------------------------------------------------------

    /**
     * Follows job [id] until it ends or [deadline], reading new log bytes into [log] on each check. A
     * dropped connection (the phone slept, the network changed) is retried until the deadline: the job
     * itself keeps running on the machine. A changed host key is never retried.
     */
    private suspend fun follow(target: RemoteTarget, id: String, deadline: Long, log: RemoteJobLog): RemoteJobs.Probe {
        var lastError: Exception? = null
        while (true) {
            keepInUse()
            try {
                return ssh.withClient(target.hostId) { client, host ->
                    val fs = sftp(client, host)
                    while (true) {
                        keepInUse()
                        val p = probe(client, host, id)
                        log.pull(fs, logPath(p.home, id), deadline, ended = !p.running)
                        if (!p.running || System.currentTimeMillis() >= deadline) return@withClient p
                        delay(pollMs)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    error("unreachable")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e.message.orEmpty().startsWith("SECURITY")) throw e
                lastError = e
                if (System.currentTimeMillis() + reconnectMs >= deadline) {
                    throw ToolException(
                        "Lost the connection to ${target.alias} while the command ran (${e.message}). It may still be running there as job $id; " +
                            "call run_command again with the same command to pick it up.",
                    )
                }
                delay(reconnectMs)
            }
        }
    }

    private suspend fun probe(client: SshClient, host: SshHost, id: String): RemoteJobs.Probe {
        val out = ssh.execOn(client, host, RemoteJobs.probe(id), 30_000)
        if (!out.startsWith("Exit code 0.")) throw ToolException("Couldn't check the job on ${host.alias}: ${out.substringAfter('\n')}")
        return RemoteJobs.Probe.parse(out.substringAfter('\n')) ?: throw ToolException("Unexpected answer from ${host.alias}: ${out.take(200)}")
    }

    private suspend fun homeOf(client: SshClient, host: SshHost): String {
        val out = ssh.execOn(client, host, RemoteJobs.portable("printf '%s\\n' \"\$HOME\""), 30_000)
        val home = out.substringAfter('\n').trim()
        if (!out.startsWith("Exit code 0.") || !home.startsWith("/")) throw ToolException("Couldn't find the home folder on ${host.alias}.")
        return home
    }

    /** The last [maxChars] of job [id]'s log, scrubbed before it's cut to them ([RemoteJobLog.MARGIN]). */
    private suspend fun tail(target: RemoteTarget, id: String, home: String, maxChars: Int): String =
        ssh.withClient(target.hostId) { client, host ->
            val fs = sftp(client, host)
            val path = logPath(home, id)
            val size = fs.stat(path)?.size ?: return@withClient ""
            val from = (size - maxChars * 2L - RemoteJobLog.MARGIN * MAX_CHAR_BYTES).coerceAtLeast(0)
            val text = SecretScrubber(vaultValues()).scrub(String(fs.readFrom(path, from, (size - from).toInt()), Charsets.UTF_8))
            (if (from > 0) text.drop(RemoteJobLog.MARGIN) else text).takeLast(maxChars)
        }

    /** This project's jobs on the machine: (name the agent uses, state). */
    private suspend fun listJobs(target: RemoteTarget): List<Pair<String, String>> {
        val out = ssh.exec(target.hostId, RemoteJobs.list(), 30_000)
        val prefix = projectPrefix(target)
        return out.substringAfter('\n').lines().mapNotNull { line ->
            val id = line.substringBefore(':').trim()
            if (!id.startsWith("$prefix-")) return@mapNotNull null
            val rest = id.removePrefix("$prefix-")
            val name = if (rest.startsWith("s-")) rest.removePrefix("s-") else id
            name to line.substringAfter(':').trim()
        }
    }

    /** The job behind a service name, or a run_command job id the agent was given. */
    private fun resolveJob(target: RemoteTarget, name: String): String =
        if (name.startsWith(projectPrefix(target) + "-") && RemoteJobs.isValidId(name)) name else serviceId(target, name)

    private fun logPath(home: String, id: String) = home.trimEnd('/') + "/.locus-jobs/$id.log"

    // ---------------------------------------------------------------------------------------------
    // Sync
    // ---------------------------------------------------------------------------------------------

    private suspend fun syncUp(fs: RemoteFs, target: RemoteTarget): SyncReport {
        val secrets = vault.valuesToSend()
        val (store, state) = stores(target.projectId).open(target.hostId, target.folder)
        val (after, report) = syncer(fs, target.localFolder, target.folder, secrets, store.journal(state), conflictsOf(target)).up(state)
        store.save(after)
        return report
    }

    /**
     * Brings the machine's changes back from [from] (the project's store and state by default). Each file changed on
     * both sides is kept in [syncConflicts] once the phone's copy is in the trash, before it is agreed. The changes already made are recorded
     * for the changes card even when the sync fails or is stopped midway.
     */
    private suspend fun syncDown(
        fs: RemoteFs,
        target: RemoteTarget,
        ctx: ToolCallContext?,
        toolName: String,
        from: Pair<SyncStore, SyncState>? = null,
    ): SyncReport {
        val (store, state) = from ?: stores(target.projectId).open(target.hostId, target.folder)
        val sync = syncer(fs, target.localFolder, target.folder, vaultValues(), store.journal(state), conflictsOf(target))
        val root = localRoot(target.localFolder)
        val touched = mutableListOf<Triple<File, Boolean, String?>>()
        // What each change left there, from what was written (or removed), never read back: another app may save it meanwhile.
        val left = HashMap<File, LeftState>()
        try {
            val (after, report) = sync.down(state) { _, file, downloaded, kind ->
                // [file] was checked to be inside the project, with no link on the way, right before this.
                check(file.canonicalPath.startsWith(root.canonicalPath + File.separator)) { "outside the project: $file" }
                val existed = file.exists()
                // Edited since it was compared: nothing is replaced or deleted, and the sync looks at it again.
                sync.compared.check(file)
                val trashId = when {
                    kind == PulledChange.Kind.DELETED -> workspace.trash(file, TrashEntry.Reason.DELETED).id
                    existed -> backUp(sync, file)
                    else -> null
                }
                // Tracked from here on: the old version is in the trash, whatever happens to the write.
                touched += Triple(file, existed, trashId)
                if (kind == PulledChange.Kind.DELETED) left[file] = LeftState.Absent
                if (downloaded != null) {
                    // Never through a link a Linux program put at the name or on the way meanwhile (Workspace.write).
                    workspace.write(file) { out -> downloaded.inputStream().use { it.copyTo(out) } }
                    LeftState.of(downloaded)?.let { left[file] = it }
                }
            }
            store.save(after)
            return report
        } finally {
            withContext(NonCancellable) { record(ctx, toolName, touched, left) }
        }
    }

    /** Copies [file] to the trash; when it was edited meanwhile, the copy goes again and [PhoneChangedException] is thrown. */
    private fun backUp(sync: RemoteSync, file: File): String {
        val id = workspace.backup(file, TrashEntry.Reason.OVERWRITTEN).id
        try {
            sync.compared.check(file)
        } catch (e: PhoneChangedException) {
            workspace.purgeTrash(id)
            throw e
        }
        return id
    }

    /** Changes made on the machine show on the turn's changes card, with undo, like the file tools' own. */
    private suspend fun record(ctx: ToolCallContext?, toolName: String, touched: List<Triple<File, Boolean, String?>>, left: Map<File, LeftState>) {
        val owner = ctx?.changeOwner ?: return
        touched.forEach { (file, existed, trashId) ->
            try {
                // A deleted file whose path a pulled folder took (#831) is recorded as before, read when recorded.
                val leftThere = left[file]?.takeUnless { it == LeftState.Absent && Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS) }
                changes.record(FileChange(owner, ctx.callId, toolName, workspace.stored(file), existed, trashId, left = leftThere))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    /**
     * A link's first sync both ways (no chat, so nothing is tracked), on the state [ProjectSyncStores.openForLink]
     * gives. What an earlier try copied is settled first; then only files both sides have stay agreed, so a link never
     * deletes anything on either side. Files holding one of [secrets] stay on the phone. Returns the report and the store it used.
     */
    private suspend fun linkSync(
        fs: RemoteFs,
        target: RemoteTarget,
        stores: ProjectSyncStores,
        secrets: Collection<String>,
        onProgress: (Int, Int) -> Unit,
    ): Pair<SyncReport, SyncStore> {
        val (store, loaded) = stores.openForLink(target.hostId, target.folder)
        val first = syncer(fs, target.localFolder, target.folder, secrets, store.journal(loaded), conflictsOf(target))
        val settled = first.settle(loaded)
        val local = first.scanLocal()
        val remote = first.scanRemote().files.orEmpty()
        val base = store.save(settled.copy(files = settled.files.filterKeys { it in local.files && it in remote }))
        val (afterUp, up) = syncer(fs, target.localFolder, target.folder, secrets, store.journal(base), conflictsOf(target)).up(base, local, onProgress)
        val saved = store.save(afterUp)
        val down = syncDown(fs, target, null, "", store to saved)
        return up.copy(pulled = down.pulled, conflicts = down.conflicts, blocked = (up.blocked + down.blocked).distinct()) to store
    }

    private suspend fun syncer(
        fs: RemoteFs,
        projectFolder: String,
        remoteFolder: String,
        secrets: Collection<String>,
        journal: SyncJournal = SyncJournal.NONE,
        onConflict: (String) -> Unit = {},
    ): RemoteSync {
        val root = localRoot(projectFolder)
        val ignore = File(root, SyncRules.IGNORE_FILE).takeIf { it.isFile }?.readText()
        return RemoteSync(fs, root, remoteFolder, SyncRules(ignore), secrets, tmpRoot, workspace.base, journal, onConflict)
    }

    /** The project's folder on the phone, which must really be in the workspace: not a link to elsewhere. */
    private fun localRoot(projectFolder: String): File {
        val clean = dev.locus.core.model.ProjectPolicy.cleanFolder(projectFolder) ?: throw ToolException("This project's folder isn't valid.")
        val dir = File(workspace.base, clean).apply { mkdirs() }
        if (!dir.canonicalPath.startsWith(workspace.base.canonicalPath + File.separator)) {
            throw ToolException("This project's folder leads outside the workspace (a link?), so it isn't synced.")
        }
        return dir
    }

    /** Keeps a file of [target] changed on both sides for the user and the agent ([syncConflicts]). */
    private fun conflictsOf(target: RemoteTarget): (String) -> Unit = { path -> syncConflicts.add(target.projectId, target.alias, listOf(path)) }

    /** [projectId]'s sync state files: `<hash>.json` (and `.journal`), and `<hash>.link.json` for a link in progress. */
    private fun stores(projectId: String) = ProjectSyncStores(stateDir, hash(projectId).take(STATE_NAME_CHARS))

    private suspend fun sftp(client: SshClient, host: SshHost): RemoteFs = when (val r = client.openSftp()) {
        is SftpResult.Success -> SftpFs(r.value)
        else -> throw ToolException("${host.alias} doesn't offer SFTP, which Locus needs to copy the project's files ($r).")
    }

    /** The saved keys to take out of what comes back from the machine; none when they can't be read. What goes there uses [valuesToSend]. */
    private suspend fun vaultValues(): Collection<String> = runCatchingCancellable { vault.valuesForScrubbing() }.getOrDefault(emptyList())

    private suspend fun aliasOf(hostId: String) = settings.current().sshHosts.firstOrNull { it.id == hostId }?.alias ?: hostId

    private suspend fun <T> lock(projectId: String, block: suspend () -> T): T = locks.getOrPut(projectId) { Mutex() }.withLock { block() }

    internal suspend fun <T> busy(projectId: String, what: RemoteActivity, block: suspend () -> T): T {
        running(projectId) { it + what }
        try {
            return block()
        } finally {
            running(projectId) { it - what }
        }
    }

    /** What runs for each project now, oldest first: chats and helpers in one project may overlap. [activity] shows the latest. */
    private val busyWith = HashMap<String, List<RemoteActivity>>()

    private fun running(projectId: String, change: (List<RemoteActivity>) -> List<RemoteActivity>) = synchronized(busyWith) {
        val now = change(busyWith[projectId].orEmpty())
        busyWith[projectId] = now
        _activity.update { if (now.isEmpty()) it - projectId else it + (projectId to now.last()) }
    }

    private fun upNote(r: SyncReport): String = buildString {
        append(if (r.uploaded == 0 && r.removedRemote == 0) "Nothing new to copy there." else "Copied ${files(r.uploaded)} there" + (if (r.removedRemote > 0) ", deleted ${r.removedRemote} there" else "") + ".")
        if (r.skippedSecrets > 0) append(" ${files(r.skippedSecrets)} with secrets never leave the phone.")
        (r.refused - r.swapped.toSet()).takeIf { it.isNotEmpty() }?.let { append(" Not copied, as they sit under a link: ${shown(it)}.") }
        r.keptOnMachine.takeIf { it.isNotEmpty() }?.let {
            append(" Not copied over, as the machine already has a file there that Locus hadn't synced: its copy was kept (if the phone's differed, the phone's is in the workspace trash): ${shown(it)}.")
        }
        r.blocked.takeIf { it.isNotEmpty() }?.let {
            append(
                " Not copied, and nothing was changed on either side, as the machine has a file where the phone has a folder of the same name " +
                    "(or the other way round), or the names differ only in case and the machine's disk ignores case: ${shown(it)}. Tell the user.",
            )
        }
        deletedNote(r)
        swappedNote(r)
    }

    /** Files deleted on one side and changed on the other: the changed one is kept. */
    private fun StringBuilder.deletedNote(r: SyncReport) {
        r.deletedHere.takeIf { it.isNotEmpty() }?.let {
            append(" Deleted on the phone but changed on the machine since the last sync, so the machine's version was kept and comes back to the phone: ${shown(it)}. Tell the user.")
        }
        r.deletedThere.takeIf { it.isNotEmpty() }?.let {
            append(" Deleted on the machine but changed on the phone since the last sync, so the phone's version is kept and is copied there again: ${shown(it)}. Tell the user.")
        }
    }

    /** The files a sync left alone because a folder on the way was replaced with a link while Locus read them. */
    private fun StringBuilder.swappedNote(r: SyncReport) {
        if (r.swapped.isEmpty()) return
        append(" Not synced, as a folder on the way was replaced with a link while Locus read them: ${shown(r.swapped)}. A program in Linux may have put it there.")
    }

    private fun shown(paths: List<String>) = paths.take(8).joinToString() + if (paths.size > 8) " and ${paths.size - 8} more" else "" 

    private fun downNote(r: SyncReport, target: RemoteTarget): String = buildString {
        if (r.pulled.isEmpty()) {
            append("No files changed there.")
        } else {
            val shown = r.pulled.take(8).joinToString { "${it.path} (${it.kind.name.lowercase()})" }
            append("Brought back ${files(r.pulled.size)}: $shown" + (if (r.pulled.size > 8) " and ${r.pulled.size - 8} more" else "") + ".")
        }
        (r.refused - r.swapped.toSet()).takeIf { it.isNotEmpty() }?.let {
            append(" Left on ${target.alias}, as their names or places on the phone aren't safe (a `..` name, or a link on the way): ${shown(it)}.")
        }
        r.blocked.takeIf { it.isNotEmpty() }?.let {
            append(
                " Not brought back, and nothing was changed on either side, as the phone has a file where ${target.alias} has a folder of the same name " +
                    "(or the other way round) with changes Locus can't put aside: ${shown(it)}. Tell the user.",
            )
        }
        deletedNote(r)
        r.leftovers.takeIf { it.isNotEmpty() }?.let {
            append(
                " Old copies Locus put aside on ${target.alias} during a sync that was cut off are still there and are never synced: ${shown(it)}. " +
                    "One may hold an edit made there, so tell the user, who can compare and delete them.",
            )
        }
        swappedNote(r)
        append(" Build outputs and dependency folders (build/, node_modules/, …) stay on ${target.alias}; copy one back with sftp_download.")
    }

    private fun files(n: Int) = if (n == 1) "1 file" else "$n files"

    /**
     * The paragraph that opens a sync note when files changed on both sides ([SyncNotes.important]): those [down]
     * brought back (the phone's copy in the trash), those [up] left that [down] didn't (none yet, or left out of it),
     * and those an earlier sync brought back without the agent being told. They count as told once this is built.
     */
    private fun important(target: RemoteTarget, up: SyncReport?, down: SyncReport?, what: String): String {
        val left = up?.changedOnBoth.orEmpty()
        val resolved = down?.conflicts.orEmpty()
        val unresolved = left.filter { it !in resolved }
        val ranWith = (left + up?.keptOnMachine.orEmpty().filter { it in resolved }).distinct()
        val earlier = syncConflicts.untold(target.projectId).filter { it !in resolved && it !in unresolved }
        val note = SyncNotes.important(target.alias, SyncNotes.Files(resolved, unresolved, earlier), ranWith, what)
        syncConflicts.told(target.projectId, resolved + unresolved + earlier)
        return note
    }

    private fun untrusted(text: String) = UntrustedContent.wrap(text.ifBlank { "(no output yet)" }, UntrustedContent.note("command output"))

    companion object {
        private const val SERVICE_SETTLE_MS = 4_000L

        /** How old [tmpRoot]'s time may get while a command is followed: well under what clearing caches takes for unused. */
        private const val MARK_AGAIN_MS = 60_000L
        private const val LOG_WINDOW = 512 * 1024
        private const val STATE_NAME_CHARS = 24

        /** The most UTF-8 bytes behind one character of a String. */
        private const val MAX_CHAR_BYTES = 3L

        private fun hash(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

        /** Every job id of a project starts with this, so one machine can serve several projects. */
        internal fun projectPrefix(target: RemoteTarget) = "p" + hash(target.projectId).take(6)

        internal fun jobId(target: RemoteTarget, kind: String, suffix: String) = "${projectPrefix(target)}-$kind-$suffix"

        internal fun serviceId(target: RemoteTarget, name: String): String {
            val slug = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(30).ifEmpty { "service" }
            return jobId(target, "s", slug)
        }

        /** A `/workspace` path (as in Linux on the phone) on the machine: under the synced folder. */
        internal fun remoteCwd(folder: String, cwd: String): String {
            val c = cwd.trim().ifEmpty { "/workspace" }
            return when {
                c == "/workspace" -> folder
                c.startsWith("/workspace/") -> folder + "/" + c.removePrefix("/workspace/").trimEnd('/')
                c.startsWith("/") || c.startsWith("~") -> c
                else -> "$folder/${c.trimEnd('/')}"
            }
        }

        /**
         * The script a job runs: the login profile (so the user's PATH and tools are there, as in their own
         * terminal), then the command in its folder. The folder comes from the model and the alias from the
         * user, so both reach the shell only single-quoted (#680); a folder with control characters is refused.
         */
        internal fun script(folder: String, alias: String, cwd: String, command: String): String {
            val dir = remoteCwd(folder, cwd)
            if (dir.any { it.isISOControl() }) {
                throw ToolException("The folder can't contain line breaks or other control characters on $alias. Give a plain folder path.")
            }
            // A folder under ~ is given as "$HOME"/'rest', since a quoted ~ isn't expanded.
            val cdTo = if (dir == "~" || dir.startsWith("~/")) "\"\$HOME\"" + dir.removePrefix("~").let { if (it.isEmpty()) "" else RemoteJobs.quote(it) } else RemoteJobs.quote(dir)
            val missing = RemoteJobs.quote("Locus: the folder $dir doesn't exist on ${alias.filterNot { it.isISOControl() }}.")
            return "[ -f \"\$HOME/.profile\" ] && . \"\$HOME/.profile\" </dev/null >/dev/null 2>&1\n" +
                "cd -- $cdTo || { printf '%s\\n' $missing; exit 97; }\n" +
                command
        }

        /** The last [count] lines of [log] (those matching [filter]), as linux_service_log shows them. */
        internal fun lastLines(log: String, count: Int, filter: Regex?): String {
            if (log.isBlank()) return "(no output yet)"
            val lines = log.lines().dropLastWhile { it.isEmpty() }.let { all -> if (filter == null) all else all.filter { filter.containsMatchIn(it) } }
            if (lines.isEmpty()) return "(no lines match the filter)"
            val picked = lines.takeLast(count)
            val skipped = lines.size - picked.size
            return (if (skipped > 0) "[$skipped earlier lines not shown]\n" else "") + picked.joinToString("\n").takeLast(30_000)
        }
    }
}
