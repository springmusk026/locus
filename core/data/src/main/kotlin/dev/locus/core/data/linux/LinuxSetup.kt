package dev.locus.core.data.linux

import android.content.Context
import androidx.annotation.StringRes
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.R
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.linux.ApkWorld
import dev.locus.core.linux.CommandResult
import dev.locus.core.linux.EngineText
import dev.locus.core.linux.engineText
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.linux.LinuxStatus
import dev.locus.core.linux.SystemCarry
import dev.locus.core.linux.UpdatePlan
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Linux packages Locus offers to add (Alpine v3.24 package names, checked on pkgs.alpinelinux.org).
 * [downloadMb] and [diskMb] are rough sizes with their main dependencies, for the install estimate:
 * the package pages list python3 7.9 MB (25 MB installed) and py3-pip 1.6 MB (5.4 MB), git 3.4 MB
 * (7 MB), nodejs 17.1 MB (46.7 MB) and npm 2.2 MB (7.5 MB), curl 0.2 MB (0.3 MB), each before
 * dependencies (aarch64, 2026-11-02).
 */
/** An offered tool: [label] is its name (not translated), [noteRes] what it is, in the app's language. */
enum class LinuxPackage(val label: String, @param:StringRes val noteRes: Int, val apk: List<String>, val downloadMb: Int, val diskMb: Int) {
    Python("Python", R.string.data_linux_package_python_note, listOf("python3", "py3-pip"), downloadMb = 11, diskMb = 35),
    Git("Git", R.string.data_linux_package_git_note, listOf("git"), downloadMb = 5, diskMb = 10),
    Node("Node.js", R.string.data_linux_package_node_note, listOf("nodejs", "npm"), downloadMb = 22, diskMb = 65),
    Curl("curl", R.string.data_linux_package_curl_note, listOf("curl"), downloadMb = 1, diskMb = 1),
}

/** How one offered package stands: unknown, already there, waiting, being installed, or failed. */
sealed interface PackageState {
    data object Unknown : PackageState
    data object Installed : PackageState
    data object Queued : PackageState
    data object Installing : PackageState
    /** Why, then apk's last lines of output when there are any. */
    data class Failed(val detail: EngineText) : PackageState
}

/**
 * What [LinuxSetup] is doing. Install, Reinstall and Update download, so they run as a foreground job.
 * Update is a reinstall that brings a newer Alpine release; both keep the home folder and put the
 * user's packages back (docs/design/linux-setup.md, "Updates keep your home"). Packages installs the
 * user's own apk packages again (the Packages screen's Missing list, the update summary's Try again);
 * it's a job too, and never touches the system itself.
 */
enum class LinuxOperation { Install, Reinstall, Update, Repair, Remove, Packages }

/**
 * Linux setup as onboarding and the Workspace's Linux card show it: whether an [operation] is
 * [running], its current [phase] and [progress] (0..1, null when unknown), each package's state, and
 * the last outcome ([message] on success, [error] on failure). [cancelled] is set when the user
 * cancelled the last install. The texts are only shown, never given to the model.
 */
data class LinuxSetupState(
    val running: Boolean = false,
    val operation: LinuxOperation? = null,
    val phase: EngineText? = null,
    val progress: Float? = null,
    val packages: Map<LinuxPackage, PackageState> = emptyMap(),
    val message: EngineText? = null,
    val error: EngineText? = null,
    val cancelled: Boolean = false,
    /** The last update or reinstall: its summary, or what it still has to put back; null once dismissed. */
    val update: LinuxUpdateReport? = null,
    /** The packages screen's last reinstall of missing packages, running or ended ([reinstallPackages]). */
    val reinstall: PackageReinstallRun? = null,
) {
    val installedPackages: Set<LinuxPackage> get() = packages.filterValues { it == PackageState.Installed }.keys

    /** An install, reinstall or update is running, which [LinuxSetup.cancel] can stop. */
    val cancellable: Boolean get() = running && operation in DOWNLOADS

    companion object {
        /** The operations that download, run as a job and can be cancelled. */
        val DOWNLOADS = setOf(LinuxOperation.Install, LinuxOperation.Reinstall, LinuxOperation.Update, LinuxOperation.Packages)
    }
}

/**
 * An install run: [packages] to add (base Linux comes first when missing); with [reinstall], a new
 * system first, keeping the home folder and putting the user's packages back; with [finishUpdate], only
 * what the last update still has to put back. [run] names this run, so a job left over from an earlier one can't reset it.
 */
data class LinuxSetupRequest(
    val packages: List<LinuxPackage>,
    val reinstall: Boolean = false,
    val run: String = "",
    val finishUpdate: Boolean = false,
    /** apk names to install again (the packages screen's Missing list); nothing else runs then. */
    val packagesAgain: List<String> = emptyList(),
)

/** What [LinuxSetup] needs from Linux, so the state machine can be tested without a phone. */
interface LinuxOps {
    val status: StateFlow<LinuxStatus>
    suspend fun ensureInstalled()
    suspend fun run(command: String, timeoutMs: Long, maxChars: Int): CommandResult
    suspend fun uninstall()
    suspend fun repair(): String

    /** This build brings a newer Alpine release than the installed one. */
    val updateAvailable: Boolean

    /** What an update or reinstall would carry over ([LinuxEnvironment.planUpdate]). */
    suspend fun planUpdate(): UpdatePlan

    /** Puts a new system in place, keeping the home folder ([LinuxEnvironment.replaceSystem]). */
    suspend fun replaceSystem(plan: SystemCarry.Journal): SystemCarry.Journal

    /** The last update's journal, or null. */
    fun updateJournal(): SystemCarry.Journal?

    /** Saves [journal], or forgets the update when null. */
    fun saveUpdateJournal(journal: SystemCarry.Journal?)

    /** A finished update's journal kept after its summary was dismissed, for the Missing list; or null. */
    fun keptUpdateJournal(): SystemCarry.Journal?

    /** Keeps [journal] after its summary is dismissed, or forgets it when null. */
    fun saveKeptUpdateJournal(journal: SystemCarry.Journal?)
}

/** [LinuxOps] on the real [LinuxEnvironment]. */
class EnvironmentLinuxOps(private val linux: LinuxEnvironment) : LinuxOps {
    override val status: StateFlow<LinuxStatus> get() = linux.status
    override suspend fun ensureInstalled() { linux.ensureInstalled() }
    override suspend fun run(command: String, timeoutMs: Long, maxChars: Int) = linux.run(command, timeoutMs = timeoutMs, maxChars = maxChars)
    override suspend fun uninstall() { linux.uninstall() }
    override suspend fun repair() = linux.repair()
    override val updateAvailable: Boolean get() = linux.updateAvailable
    override suspend fun planUpdate() = linux.planUpdate()
    override suspend fun replaceSystem(plan: SystemCarry.Journal) = linux.replaceSystem(plan)
    override fun updateJournal() = linux.updateJournal()
    override fun saveUpdateJournal(journal: SystemCarry.Journal?) = linux.saveUpdateJournal(journal)
    override fun keptUpdateJournal() = linux.keptUpdateJournal()
    override fun saveKeptUpdateJournal(journal: SystemCarry.Journal?) = linux.saveKeptUpdateJournal(journal)
}

/**
 * Installs, repairs and removes Locus's Linux system and its packages: the one place this happens,
 * shared by onboarding's Workspace step and the Workspace screen's Linux card (docs/design/linux-setup.md).
 *
 * Install and Reinstall download for minutes, so they run in [background] (a WorkManager job in the
 * foreground with a progress notification, [LinuxSetupWorker]) and survive leaving the screen, or the
 * app. The job calls back into [execute], which updates [state] here, in the same process, where the
 * screens read it. Repair and Remove are quick and local, so they run in the application [scope].
 * One operation runs at a time.
 *
 * Nothing here runs unless the user asked: the download is third-party software that F-Droid hasn't
 * checked (see [LinuxEnvironment.ensureInstalled]).
 */
@Singleton
class LinuxSetup(
    private val linux: LinuxOps,
    private val scope: CoroutineScope,
    /** Runs install requests outside any screen; null runs them in [scope] (tests). */
    private val background: Background?,
    /** Locus's coding agents, which an update installs again. */
    private val agents: LinuxAgentRecipes = LinuxAgentRecipes.None,
) {
    @Inject constructor(
        environment: LinuxEnvironment,
        @ApplicationScope scope: CoroutineScope,
        @ApplicationContext context: Context,
        agents: LinuxAgentRecipes,
    ) : this(EnvironmentLinuxOps(environment), scope, LinuxSetupWorker.Launcher(context), agents)

    /** Starts and cancels [execute] somewhere that outlives the screen. */
    interface Background {
        /** Hands [request] over; [onRejected] is called if it turns out it wasn't accepted (WorkManager's enqueue failed). */
        fun start(request: LinuxSetupRequest, onRejected: (Throwable) -> Unit)
        fun cancel()
    }

    private val _state = MutableStateFlow(LinuxSetupState())
    val state: StateFlow<LinuxSetupState> = _state.asStateFlow()

    val status: StateFlow<LinuxStatus> get() = linux.status

    private val lock = Mutex()

    private val updater = LinuxUpdater(linux, agents) { text, fraction -> _state.update { it.copy(phase = text, progress = fraction) } }

    private val missing = MissingReinstaller(linux, { text, fraction -> _state.update { it.copy(phase = text, progress = fraction) } }) { run ->
        _state.update { it.copy(reinstall = run) }
    }

    init {
        // An update that stopped, or whose summary wasn't dismissed yet, shows again after a restart.
        scope.launch { runCatching { loadUpdate() } }
    }

    /** An inline run (no [background]), kept so [cancel] can stop it. */
    private var inline: Job? = null

    /** True between [install] and the end of its run, including while the job waits to start. */
    @Volatile
    private var pending = false

    /** The run the card shows ([LinuxSetupRequest.run]): what a job's end ([jobEnded], [notStarted]) must name to reset it. */
    @Volatile
    private var currentRun = ""

    private fun newRun(): String = java.util.UUID.randomUUID().toString().also { currentRun = it }

    /**
     * Installs Linux if it's missing, then [packages] that aren't installed yet. With [reinstall], first
     * removes Linux (packages included; the workspace stays). Ignored while something else runs.
     */
    fun install(packages: Collection<LinuxPackage>, reinstall: Boolean = false) =
        start(LinuxSetupRequest(LinuxPackage.entries.filter { it in packages }, reinstall, newRun()))

    /** Puts back what the last update couldn't (it was offline, cancelled, or the app was stopped). */
    fun finishUpdate() = start(LinuxSetupRequest(emptyList(), run = newRun(), finishUpdate = true))

    /**
     * Installs [names] again (the packages screen's Missing list, or the update summary's Try again):
     * apk update, then all at once, or one by one to say which failed. Ignored while something else runs.
     */
    fun reinstallPackages(names: List<String>) {
        val valid = names.filter(ApkWorld::isPackageName).distinct()
        if (valid.isEmpty() || _state.value.running || pending) return
        _state.update { it.copy(reinstall = PackageReinstallRun(valid)) }
        start(LinuxSetupRequest(emptyList(), run = newRun(), packagesAgain = valid))
    }

    /**
     * The packages recorded as the user's own (world, the update's journal, or the one kept after its
     * summary was dismissed) that aren't in [installed] (apk's names and provides).
     */
    suspend fun missingPackages(installed: Set<String>): List<MissingPackage> {
        val world = runCatchingCancellable { linux.planUpdate().packages }.getOrDefault(emptyList())
        val journal = runCatchingCancellable { linux.updateJournal()?.takeIf(MissingPackages::isRecord) ?: linux.keptUpdateJournal() }.getOrNull()
        val last = _state.value.reinstall?.takeUnless { it.running }
        return MissingPackages.of(world, journal, installed, last?.failed.orEmpty(), last?.done.orEmpty())
    }

    /** What a reinstall or update would keep, put back and back up now, for the sheet that asks first. */
    suspend fun previewUpdate(): LinuxUpdatePreview {
        val waiting = linux.updateJournal()?.takeIf { it.step == SystemCarry.Step.REINSTALLING }
        return updater.preview(_state.value.installedPackages.flatMap { it.apk } + waiting?.pendingPackages.orEmpty(), waiting?.pendingAgents.orEmpty())
    }

    /** Forgets the last update's summary once the user has read it (an unfinished one stays). */
    fun dismissUpdate() {
        val report = _state.value.update ?: return
        if (!report.finished || _state.value.running) return
        _state.update { it.copy(update = null) }
        // Under the lock, as every journal write is. What it couldn't put back stays known to the Missing list.
        scope.launch {
            lock.withLock {
                runCatching {
                    linux.updateJournal()?.takeIf { it.step == SystemCarry.Step.DONE }?.let(linux::saveKeptUpdateJournal)
                    linux.saveUpdateJournal(null)
                }
            }
        }
    }

    private fun operationOf(request: LinuxSetupRequest): LinuxOperation = when {
        request.packagesAgain.isNotEmpty() -> LinuxOperation.Packages
        request.finishUpdate -> if (_state.value.update?.isUpdate == true) LinuxOperation.Update else LinuxOperation.Reinstall
        request.reinstall -> if (linux.updateAvailable) LinuxOperation.Update else LinuxOperation.Reinstall
        else -> LinuxOperation.Install
    }

    private fun start(request: LinuxSetupRequest) {
        if (_state.value.running || pending) return
        pending = true
        // Show it at once; the job may take a moment to start.
        _state.update {
            it.copy(
                running = true,
                operation = operationOf(request),
                phase = EngineText.Res(R.string.data_linux_phase_starting),
                progress = null,
                error = null,
                message = null,
                cancelled = false,
                // The last package reinstall's outcome is old news once anything else runs.
                reinstall = it.reinstall.takeIf { request.packagesAgain.isNotEmpty() },
            )
        }
        if (background == null) {
            inline = launchGuarded(request.run) { execute(request) }
            return
        }
        try {
            background.start(request) { e -> notStarted(e, request.run) }
        } catch (e: Throwable) {
            // WorkManager refused it outright: no job will ever call execute.
            notStarted(e, request.run)
        }
    }

    /** Cancels an install or reinstall; whatever it downloaded and unpacked so far is deleted. */
    fun cancel() {
        if (!_state.value.cancellable) return
        // A job cancelled before it started never runs execute, which would otherwise reset this.
        // Reset first, so the job's own end (jobEnded, notStarted) finds nothing left to do.
        if (!executing) finish(cancelled = true)
        background?.cancel() ?: inline?.cancel()
    }

    /**
     * Called by [LinuxSetupWorker] when its job ends, however it ended. A job stopped or failed before
     * it reached [execute] (cancelled from the notification while waiting, say) resets the card,
     * which would otherwise say "Starting" until Locus restarts. A job of an earlier [run] (one the
     * user cancelled before starting another) changes nothing.
     */
    fun jobEnded(run: String, stopped: Boolean) {
        if (run != currentRun || executing || !pending) return
        finish(cancelled = stopped)
    }

    /** [run] was never started ([cause]): the card says so and a new try can start. */
    private fun notStarted(cause: Throwable, run: String) {
        if (run != currentRun || executing || !pending) return
        val why = cause.message ?: cause::class.simpleName.orEmpty()
        _state.update { it.copy(error = EngineText.Res(R.string.data_linux_not_started, why)) }
        finish(cancelled = false)
    }

    /** [block] in [scope]; if the coroutine is cancelled before its body starts, [run] is reset ([notStarted]). */
    private fun launchGuarded(run: String, block: suspend () -> Unit): Job {
        val started = AtomicBoolean(false)
        return scope.launch {
            started.set(true)
            block()
        }.also { job ->
            job.invokeOnCompletion { cause -> if (cause != null && !started.get()) notStarted(cause, run) }
        }
    }

    @Volatile
    private var executing = false

    /**
     * Runs an install request; called by [LinuxSetupWorker] (or inline in tests). apk update runs once,
     * then apk add per package, so each package gets its own progress and result. Failures end up in
     * [state], never thrown; cancellation is rethrown after the state is reset.
     */
    suspend fun execute(request: LinuxSetupRequest) = lock.withLock {
        executing = true
        // A job WorkManager re-ran after Locus restarted owns the card from here.
        currentRun = request.run
        pending = true
        val chosen = request.packages
        _state.update { s ->
            s.copy(
                running = true,
                operation = operationOf(request),
                phase = null,
                progress = null,
                error = null,
                message = null,
                cancelled = false,
                reinstall = s.reinstall.takeIf { request.packagesAgain.isNotEmpty() },
                packages = (if (request.reinstall) emptyMap() else s.packages) + chosen.associateWith { PackageState.Queued },
            )
        }
        var cancelled = false
        try {
            if (request.reinstall || request.finishUpdate) {
                runUpdate(request)
                return@withLock
            }
            if (request.packagesAgain.isNotEmpty()) {
                runPackagesAgain(request.packagesAgain.filter(ApkWorld::isPackageName))
                return@withLock
            }
            if (linux.status.value != LinuxStatus.Ready) {
                phase(R.string.data_linux_phase_installing_alpine)
                linux.ensureInstalled()
                // A system that had a home but no marker is carried like an update; its packages show as still to put back.
                runCatching { loadUpdate() }
            }
            if (chosen.isEmpty()) {
                _state.update { it.copy(message = EngineText.Res(R.string.data_linux_ready)) }
                refreshInstalled()
                return@withLock
            }
            phase(R.string.data_linux_phase_checking)
            val already = installedPackages()
            setPackages(chosen.filter { it in already }.associateWith { PackageState.Installed })
            val todo = chosen.filterNot { it in already }
            if (todo.isNotEmpty()) {
                phase(R.string.data_linux_phase_updating)
                val update = linux.run("apk update", timeoutMs = 5 * 60_000L, maxChars = 4_000)
                if (update.exitCode != 0) {
                    val why = EngineText.Res(if (update.timedOut) R.string.data_linux_update_timed_out else R.string.data_linux_update_unreachable)
                    setPackages(todo.associateWith { PackageState.Failed(why) })
                    _state.update { it.copy(error = withOutput(EngineText.Res(R.string.data_linux_update_failed, why), update.output)) }
                    return@withLock
                }
                todo.forEachIndexed { i, p ->
                    _state.update { it.copy(phase = EngineText.Res(R.string.data_linux_phase_installing_package, p.label, i + 1, todo.size), progress = i.toFloat() / todo.size) }
                    setPackages(mapOf(p to PackageState.Installing))
                    val r = runCatching { linux.run("apk add --no-progress ${p.apk.joinToString(" ")}", timeoutMs = 10 * 60_000L, maxChars = 6_000) }
                    val state = r.fold(
                        onSuccess = { res ->
                            when {
                                res.exitCode == 0 -> PackageState.Installed
                                res.timedOut -> PackageState.Failed(withOutput(EngineText.Res(R.string.data_linux_package_timed_out), res.output))
                                else -> PackageState.Failed(withOutput(EngineText.Res(R.string.data_linux_package_exit, res.exitCode.toString()), res.output))
                            }
                        },
                        onFailure = { e -> if (e is CancellationException) throw e else PackageState.Failed(e.engineText()) },
                    )
                    setPackages(mapOf(p to state))
                }
            }
            val failed = chosen.count { _state.value.packages[it] is PackageState.Failed }
            _state.update {
                when {
                    failed > 0 -> it.copy(error = EngineText.Plural(R.plurals.data_linux_packages_failed, failed, failed, chosen.size))
                    else -> it.copy(message = EngineText.Res(R.string.data_linux_installed, chosen.joinToString { p -> p.label }))
                }
            }
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        } catch (e: Throwable) {
            _state.update { it.copy(error = e.engineText()) }
        } finally {
            executing = false
            finish(cancelled)
        }
    }

    /**
     * A reinstall or update (or the rest of one): a new system with the home folder kept, unless one is
     * waiting for its packages already, then the packages and agents put back. Each step is in the
     * journal, so a stop (offline, cancel, the app killed) is finished later with [finishUpdate].
     */
    private suspend fun runUpdate(request: LinuxSetupRequest) {
        val waiting = linux.updateJournal()?.takeIf { it.step == SystemCarry.Step.REINSTALLING }
        if (request.finishUpdate && waiting == null) {
            loadUpdate()
            return
        }
        // A new reinstall while an earlier one still waits for packages carries those over: the system it
        // replaces doesn't list them (they were never put back in it).
        val journal = if (request.finishUpdate && waiting != null) {
            waiting
        } else {
            updater.start(SystemCarry.Journal.newStamp(), request.packages.flatMap { it.apk } + waiting?.pendingPackages.orEmpty(), waiting?.pendingAgents.orEmpty())
                // A new update replaces the record of a dismissed one, as its journal always did.
                .also { runCatching { linux.saveKeptUpdateJournal(null) } }
        }
        showUpdate(journal)
        val outcome = try {
            updater.reinstall(journal)
        } finally {
            // Cancelled or not: the card shows what's back and what's left.
            runCatching { loadUpdate() }
        }
        showUpdate(outcome.journal)
        runCatching { refreshInstalled() }
        val report = _state.value.update
        _state.update {
            when {
                outcome.error != null -> it.copy(error = EngineText.Res(R.string.data_linux_update_unfinished, outcome.error))
                report == null -> it
                report.isUpdate -> it.copy(message = EngineText.Res(R.string.data_linux_updated, report.to))
                else -> it.copy(message = EngineText.Res(R.string.data_linux_reinstalled_kept))
            }
        }
    }

    /** The packages screen's reinstall; the card says how it went, and its summary is read again from the journal. */
    private suspend fun runPackagesAgain(names: List<String>) {
        val run = try {
            missing.run(names)
        } finally {
            runCatching { loadUpdate() }
        }
        runCatching { refreshInstalled() }
        // Packages that didn't come back are the Packages screen's to explain, row by row: a note, not an error.
        // Only an apk update that failed (nothing was tried) is one.
        _state.update {
            when {
                run.error != null -> it.copy(error = EngineText.Res(R.string.data_linux_update_failed, run.error))
                run.failed.isNotEmpty() -> it.copy(message = EngineText.Plural(R.plurals.data_linux_packages_again_failed, run.failed.size, run.failed.size, names.size))
                else -> it.copy(message = EngineText.Res(R.string.data_linux_installed, names.joinToString()))
            }
        }
    }

    private fun showUpdate(journal: SystemCarry.Journal) = _state.update { it.copy(update = LinuxUpdateReport.of(journal, agents)) }

    private fun loadUpdate() {
        val journal = linux.updateJournal()
        _state.update { it.copy(update = journal?.let { j -> LinuxUpdateReport.of(j, agents) }) }
    }

    /** A cancelled update that already put the new system in place keeps it, and says what's left. */
    private fun cancelledMessage(s: LinuxSetupState): EngineText = when {
        s.operation == LinuxOperation.Packages -> EngineText.Res(R.string.data_linux_packages_cancelled)
        s.operation in setOf(LinuxOperation.Update, LinuxOperation.Reinstall) && s.update?.finished == false -> EngineText.Res(R.string.data_linux_update_paused)
        else -> EngineText.Res(R.string.data_linux_cancelled)
    }

    /** Ends a run: nothing running, no package left waiting. */
    private fun finish(cancelled: Boolean) {
        pending = false
        _state.update { s ->
            s.copy(
                running = false,
                phase = null,
                progress = null,
                cancelled = cancelled,
                message = if (cancelled) cancelledMessage(s) else s.message,
                reinstall = s.reinstall?.copy(running = false),
                packages = s.packages.mapValues { (_, v) -> if (v == PackageState.Queued || v == PackageState.Installing) PackageState.Unknown else v },
            )
        }
    }

    /**
     * Rewrites the files Locus manages in Linux and checks it starts (see [LinuxEnvironment.repair]);
     * packages and the workspace are kept.
     */
    fun repair() = quick(LinuxOperation.Repair, R.string.data_linux_phase_repairing) {
        val release = linux.repair()
        EngineText.Res(R.string.data_linux_repaired, release)
    }

    /** Removes Linux and its packages (services stop first). The workspace is kept. */
    fun remove() = quick(LinuxOperation.Remove, R.string.data_linux_phase_removing) {
        linux.uninstall()
        _state.update { it.copy(packages = emptyMap()) }
        EngineText.Res(R.string.data_linux_removed)
    }

    /** Clears the last outcome once a screen has shown it. */
    fun outcomeShown() = _state.update { it.copy(message = null, cancelled = false) }

    /** Reads which offered packages are installed (`apk info -e`), when Linux is ready and nothing runs. */
    fun refreshPackages() {
        if (_state.value.running || linux.status.value != LinuxStatus.Ready) return
        scope.launch { runCatching { refreshInstalled() } }
    }

    private fun quick(operation: LinuxOperation, @StringRes phase: Int, block: suspend () -> EngineText) {
        if (_state.value.running || pending) return
        pending = true
        _state.update { it.copy(running = true, operation = operation, phase = EngineText.Res(phase), progress = null, error = null, message = null, cancelled = false, reinstall = null) }
        launchGuarded(newRun()) {
            lock.withLock {
                try {
                    val done = block()
                    _state.update { it.copy(message = done) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    _state.update { it.copy(error = e.engineText()) }
                } finally {
                    finish(cancelled = false)
                }
            }
        }
    }

    private suspend fun refreshInstalled() {
        val installed = installedPackages()
        _state.update { s ->
            s.copy(packages = LinuxPackage.entries.associateWith { p -> if (p in installed) PackageState.Installed else s.packages[p].takeUnless { it == PackageState.Installed } ?: PackageState.Unknown })
        }
    }

    private fun phase(@StringRes text: Int) = _state.update { it.copy(phase = EngineText.Res(text), progress = null) }

    private fun setPackages(states: Map<LinuxPackage, PackageState>) = _state.update { it.copy(packages = it.packages + states) }

    /** The offered packages whose apk names are all installed. */
    private suspend fun installedPackages(): Set<LinuxPackage> {
        val names = LinuxPackage.entries.flatMap { it.apk }.distinct()
        val r = linux.run(names.joinToString("; ") { "apk info -e $it >/dev/null 2>&1 && echo ok:$it" } + "; true", timeoutMs = 60_000, maxChars = 4_000)
        val ok = r.output.lines().map { it.trim() }.filter { it.startsWith("ok:") }.map { it.removePrefix("ok:") }.toSet()
        return LinuxPackage.entries.filter { p -> p.apk.all { it in ok } }.toSet()
    }

    private fun tail(output: String) = output.trim().lines().takeLast(6).joinToString("\n")

    /** [text], then the last lines of [output] on the lines below, when there are any. */
    private fun withOutput(text: EngineText, output: String): EngineText =
        tail(output).takeIf { it.isNotEmpty() }?.let { EngineText.Res(R.string.data_linux_with_output, text, it) } ?: text
}
