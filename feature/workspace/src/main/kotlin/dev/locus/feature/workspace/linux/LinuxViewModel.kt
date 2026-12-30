package dev.locus.feature.workspace.linux

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.linux.LinuxFacts
import dev.locus.core.data.linux.LinuxPackage
import dev.locus.core.data.linux.LinuxPanel
import dev.locus.core.data.linux.LinuxSetup
import dev.locus.core.data.linux.LinuxUpdatePreview
import dev.locus.core.data.linux.LinuxUpdateReport
import dev.locus.core.data.linux.MeteredDownload
import dev.locus.core.data.linux.MeteredGate
import dev.locus.core.data.linux.PackageReinstallRun
import dev.locus.core.data.linux.LinuxOperation
import dev.locus.core.data.network.NetworkMetering
import dev.locus.core.data.linux.PackageState
import dev.locus.core.data.linux.linuxPanel
import dev.locus.core.linux.EngineText
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.linux.LinuxStatus
import dev.locus.core.terminal.TerminalSessions
import dev.locus.core.data.di.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The Workspace's Linux card: [panel] is the one state it shows, [packages] each offered package's
 * state, [selected] the ones ticked to install, [error] the last operation's failure (shown in the
 * card until the next one), and [message] a one-off outcome for the feedback channel.
 */
data class LinuxUiState(
    val panel: LinuxPanel,
    val packages: Map<LinuxPackage, PackageState> = emptyMap(),
    val selected: Set<LinuxPackage> = emptySet(),
    val error: EngineText? = null,
    val message: EngineText? = null,
    /** The last update or reinstall: its summary, or what it still has to put back. */
    val update: LinuxUpdateReport? = null,
    /** The sheet that says what an update or reinstall keeps and puts back, while it's open. */
    val updateSheet: UpdateSheet? = null,
    /** The last package reinstall when it was the last operation, so its error's "Fix with …" names the packages. */
    val packagesRun: PackageReinstallRun? = null,
)

/**
 * The update or reinstall sheet: [preview] is null while Locus reads what's installed, and [failed]
 * when it couldn't (the sheet then still lets the user go ahead).
 */
data class UpdateSheet(val update: Boolean, val preview: LinuxUpdatePreview? = null, val failed: Boolean = false)

/**
 * Drives the Linux card in the Workspace (docs/design/linux-setup.md). Installing, repairing and
 * removing go through [LinuxSetup], the same use case onboarding uses; this adds the facts the card
 * shows (version, disk use, services, Android's kills) and the package selection.
 */
@HiltViewModel
class LinuxViewModel(
    private val setup: LinuxSetup,
    private val linux: LinuxEnvironment,
    /** Where the Linux install notice's acceptance is kept ([LinuxConsentGate]). */
    settings: dev.locus.core.data.repository.SettingsRepository,
    /** Where the services are read (Dispatchers.IO in the app); a test passes its graph's dispatcher. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Whether the network costs per byte, asked before packages are downloaded again. */
    metering: NetworkMetering = NetworkMetering.Unmetered,
    /** At critical heat, running services to suggest stopping; null in tests that don't need it. */
    private val heat: dev.locus.core.data.device.LinuxHeatAdvice? = null,
    /** Closes every terminal tab, before Linux is removed or reinstalled from under them. */
    private val closeTerminals: () -> Unit,
) : ViewModel() {

    @Inject constructor(
        setup: LinuxSetup,
        linux: LinuxEnvironment,
        settings: dev.locus.core.data.repository.SettingsRepository,
        terminals: TerminalSessions,
        @IoDispatcher io: CoroutineDispatcher,
        metering: NetworkMetering,
        heat: dev.locus.core.data.device.LinuxHeatAdvice,
    ) : this(setup, linux, settings, io, metering, heat, { terminals.closeAll() })

    /** Services to suggest stopping while the phone is critically hot (never stopped without the user). */
    val heatServices: StateFlow<List<String>> = heat?.suggestion ?: MutableStateFlow(emptyList())

    fun stopServicesForHeat() = heat?.stopAll()

    fun dismissHeatServices() = heat?.dismiss()

    /** The Linux install notice: every download of Linux asks through it first (docs/design/linux-setup.md, "Consent"). */
    val consent = dev.locus.core.data.linux.LinuxConsentGate<dev.locus.core.data.linux.InstallEstimate>(settings, viewModelScope)

    private val selected = MutableStateFlow(DEFAULT_PACKAGES)
    private val facts = MutableStateFlow(versionFacts(LinuxFacts()))

    /** On a metered connection, the question before an update, reinstall or Finish downloads packages again. */
    val metered = MeteredGate(metering)

    /** The update and reinstall sheet and the report's actions. */
    val updates = LinuxUpdateControl(setup, consent, metered, viewModelScope, io)

    /** The installed release, and the newer one this build brings, if any. */
    private fun versionFacts(f: LinuxFacts) = f.copy(version = linux.installedVersion ?: linux.version, updateTo = linux.version.takeIf { linux.updateAvailable })

    /** Services, read every few seconds while the card is on screen. */
    private val services = flow {
        while (true) {
            emit(if (linux.status.value == LinuxStatus.Ready) linux.serviceStatuses() else emptyList())
            delay(SERVICE_POLL_MS)
        }
    }.flowOn(io).distinctUntilChanged()

    val uiState: StateFlow<LinuxUiState> = combine(
        combine(linux.status, setup.state, selected, ::Triple),
        combine(facts, services, linux.androidKill, ::Triple),
        updates.sheet,
    ) { (status, run, picked), (known, running, killed), open ->
        val installed = run.installedPackages
        LinuxUiState(
            panel = linuxPanel(status, run, known.copy(services = running, killed = killed), picked),
            packages = run.packages,
            selected = picked - installed,
            error = run.error.takeIf { status == LinuxStatus.Ready && !run.running },
            message = run.message,
            update = run.update,
            updateSheet = open,
            packagesRun = run.reinstall.takeIf { run.operation == LinuxOperation.Packages },
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        LinuxUiState(linuxPanel(linux.status.value, setup.state.value, facts.value, selected.value), selected = selected.value),
    )

    init {
        // Once Linux is ready and idle (installed, repaired, or an operation finished): how much
        // space it takes, and which packages are there. Installed packages are no longer "to add".
        viewModelScope.launch {
            combine(linux.status, setup.state.map { it.running }) { status, running -> status == LinuxStatus.Ready && !running }
                .distinctUntilChanged()
                .collect { ready ->
                    if (ready) {
                        facts.update { versionFacts(it).copy(diskBytes = runCatching { linux.diskUsage() }.getOrNull()) }
                        setup.refreshPackages()
                        selected.value = emptySet()
                    } else if (linux.status.value != LinuxStatus.Ready && !setup.state.value.running) {
                        facts.update { it.copy(diskBytes = null) }
                        selected.value = DEFAULT_PACKAGES
                    }
                }
        }
    }

    fun toggle(p: LinuxPackage) {
        if (setup.state.value.packages[p] == PackageState.Installed || setup.state.value.running) return
        selected.update { if (p in it) it - p else it + p }
    }

    /** Installs Linux (when missing) and the ticked packages; also Try again after a failure. */
    fun install() {
        val packages = selected.value - setup.state.value.installedPackages
        val estimate = dev.locus.core.data.linux.InstallEstimate.of(packages, linuxInstalled = linux.status.value == LinuxStatus.Ready)
        consent.run(estimate) { setup.install(packages) }
    }

    fun cancel() = setup.cancel()

    fun repair() = setup.repair()

    /**
     * A new system with the home folder kept and the user's packages put back (an update when this
     * build brings a newer release). It downloads, so it asks through the install notice first.
     */
    fun reinstall() {
        val sheet = updates.sheet.value
        updates.close()
        val packages = setup.state.value.installedPackages
        val kind = if (sheet?.update ?: linux.updateAvailable) MeteredDownload.Kind.Update else MeteredDownload.Kind.Reinstall
        val preview = sheet?.preview
        metered.run(MeteredDownload(kind, preview?.packages?.size ?: packages.sumOf { it.apk.size }, preview?.agents?.size ?: 0)) {
            consent.run(dev.locus.core.data.linux.InstallEstimate.of(packages)) {
                closeTerminals()
                setup.install(packages, reinstall = true)
            }
        }
    }

    fun remove() {
        closeTerminals()
        setup.remove()
    }

    fun stopService(name: String) {
        viewModelScope.launch { linux.stopService(name) }
    }

    fun dismissKill() = linux.dismissAndroidKill()

    fun messageShown() = setup.outcomeShown()

    companion object {
        val DEFAULT_PACKAGES = setOf(LinuxPackage.Python, LinuxPackage.Git)
        private const val SERVICE_POLL_MS = 5_000L
    }
}
