package dev.locus.feature.workspace.linux.health

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.linux.InstallEstimate
import dev.locus.core.data.linux.LinuxConsentGate
import dev.locus.core.data.linux.LinuxSetup
import dev.locus.core.data.linux.MeteredDownload
import dev.locus.core.data.linux.MeteredGate
import dev.locus.core.data.linux.MissingPackage
import dev.locus.core.data.linux.PackageReinstallRun
import dev.locus.core.data.network.NetworkMetering
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.designsystem.UiText
import dev.locus.core.linux.EngineText
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.feature.workspace.R
import dev.locus.feature.workspace.linux.toUiText
import dev.locus.core.model.runCatchingCancellable
import dev.locus.core.linux.LinuxInventory
import dev.locus.core.linux.LinuxProbe
import dev.locus.core.linux.LinuxStatus
import dev.locus.core.linux.engineText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** What the packages screen reads and does; replaced in tests. */
interface LinuxPackagesSource {
    suspend fun packages(): List<LinuxInventory.Package>?
    suspend fun upgrades(): List<LinuxInventory.Upgrade>
    suspend fun uninstall(name: String)
}

/**
 * [all] is false for "You installed" (the default) and true for every package; [shown] is the
 * filtered list, computed off the main thread so typing stays smooth with hundreds of packages.
 */
data class LinuxPackagesUiState(
    val status: LinuxStatus,
    val packages: List<LinuxInventory.Package>? = null,
    val shown: List<LinuxInventory.Package> = emptyList(),
    val query: String = "",
    val all: Boolean = false,
    val loading: Boolean = false,
    val error: UiText? = null,
    val upgrades: List<LinuxInventory.Upgrade>? = null,
    val checkingUpgrades: Boolean = false,
    val upgradesError: UiText? = null,
    val uninstalling: String? = null,
    val message: LinuxHealthUiState.Message? = null,
    val missing: MissingState = MissingState(),
) {
    val userCount: Int get() = packages?.count { it.userInstalled } ?: 0

    /**
     * An apk command runs now (an uninstall, the update check, a reinstall here, or any Linux operation):
     * apk takes one at a time, so every other apk control waits.
     */
    val apkBusy: Boolean get() = uninstalling != null || checkingUpgrades || missing.running || missing.blocked
}

/**
 * The Missing section (docs/design/linux-setup.md, "Updates keep your home"): [packages] recorded as the
 * user's own but not installed, the last reinstall [run], its [phase] and [progress] while it runs,
 * and [blocked] while another apk command or Linux operation runs. [release] is the installed Alpine, for "not in Alpine X".
 */
data class MissingState(
    val packages: List<MissingPackage> = emptyList(),
    val run: PackageReinstallRun? = null,
    val phase: EngineText? = null,
    val progress: Float? = null,
    val blocked: Boolean = false,
    val release: String = "",
) {
    val running: Boolean get() = run?.running == true
}

/**
 * The Linux packages screen (docs/design/linux-health.md#packages), opened from the health screen.
 * [filtering] runs the filter off the main thread; tests pass a test dispatcher.
 */
@HiltViewModel
class LinuxPackagesViewModel(
    private val linux: LinuxEnvironment,
    private val source: LinuxPackagesSource,
    /** Reads what's missing and installs it again, as the Linux card's runs do. */
    private val setup: LinuxSetup,
    settings: SettingsRepository,
    metering: NetworkMetering,
    private val filtering: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    @Inject constructor(linux: LinuxEnvironment, setup: LinuxSetup, settings: SettingsRepository, metering: NetworkMetering) : this(
        linux,
        object : LinuxPackagesSource {
            private val probe by lazy { LinuxProbe(linux) }
            override suspend fun packages() = probe.packages()
            override suspend fun upgrades() = probe.upgrades()
            override suspend fun uninstall(name: String) = probe.uninstall(name)
        },
        setup,
        settings,
        metering,
    )

    /** The Linux install notice, before Reinstall downloads (docs/design/linux-setup.md, "Consent"). */
    val consent = LinuxConsentGate<InstallEstimate>(settings, viewModelScope)

    /** On a metered connection, the question before Reinstall downloads. */
    val metered = MeteredGate(metering)

    private val local = MutableStateFlow(LinuxPackagesUiState(linux.status.value))

    /** A package list and the part of it the filter shows, always from the same snapshot. */
    private class Listing(val packages: List<LinuxInventory.Package>?, val shown: List<LinuxInventory.Package>)

    private val listing = local
        .map { Triple(it.packages, it.query, it.all) }
        .distinctUntilChanged()
        .map { (pkgs, query, all) -> Listing(pkgs, pkgs?.let { LinuxInventory.filter(it, query, all) }.orEmpty()) }
        .flowOn(filtering)

    // packages and shown come from the listing together: a reload that lands while the filter is still
    // running keeps the previous list on screen instead of pairing the new list with the old filter.
    val uiState: StateFlow<LinuxPackagesUiState> = combine(local, linux.status, listing, setup.state) { s, status, l, run ->
        val again = run.reinstall
        val missing = s.missing.copy(
            run = again,
            phase = run.phase.takeIf { again?.running == true },
            progress = run.progress.takeIf { again?.running == true },
            blocked = (run.running && again?.running != true) || s.uninstalling != null || s.checkingUpgrades,
        )
        s.copy(status = status, packages = l.packages, shown = l.shown, missing = missing)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), local.value)

    init {
        viewModelScope.launch {
            linux.status.map { it == LinuxStatus.Ready }.distinctUntilChanged().collect { ready ->
                if (ready) load() else local.update { it.copy(packages = null, upgrades = null, error = null, loading = false) }
            }
        }
        // A reinstall (here, or an update from the Linux card) changed what's installed: read it again.
        viewModelScope.launch {
            setup.state.map { it.running }.distinctUntilChanged().drop(1).filter { !it }.collect { load() }
        }
    }

    /** The listing being read; a newer [load] replaces it, so an older one can't land after it. */
    private var loading: Job? = null

    fun load() {
        if (linux.status.value != LinuxStatus.Ready) return
        local.update { it.copy(loading = it.packages == null, error = null) }
        loading?.cancel()
        loading = viewModelScope.launch {
            val result = try {
                Result.success(source.packages())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            val pkgs = result.getOrNull()
            // A world entry may name what a package provides (`pkgconfig` for pkgconf): that's installed too.
            val installed = pkgs?.flatMapTo(HashSet()) { listOf(it.name) + it.provides }
            val missing = installed?.let { runCatchingCancellable { setup.missingPackages(it) }.getOrNull() }.orEmpty()
            local.update { s ->
                s.copy(
                    packages = pkgs,
                    loading = false,
                    error = result.exceptionOrNull()?.let { it.engineText().toUiText() }
                        ?: if (pkgs == null) UiText.Res(R.string.workspace_packages_database_unreadable) else null,
                    missing = s.missing.copy(packages = missing, release = linux.installedVersion ?: linux.version),
                )
            }
        }
    }

    /** Installs one missing package again. */
    fun reinstall(name: String) = reinstallNames(listOf(name))

    /** Installs every missing package again. */
    fun reinstallAll() = reinstallNames(local.value.missing.packages.map { it.name })

    /** Asks on a metered connection, then through the install notice, then installs [names] again. */
    private fun reinstallNames(names: List<String>) {
        if (names.isEmpty() || apkBusy()) return
        metered.run(MeteredDownload(MeteredDownload.Kind.Packages, names.size)) {
            // Checked again: something may have started while the questions were open.
            consent.run(InstallEstimate.of(emptyList(), linuxInstalled = true)) { if (!apkBusy()) setup.reinstallPackages(names) }
        }
    }

    /** An uninstall, the update check or a Linux operation (a reinstall included) is running. */
    private fun apkBusy(): Boolean = local.value.uninstalling != null || local.value.checkingUpgrades || setup.state.value.running

    fun setQuery(query: String) = local.update { it.copy(query = query) }

    fun showAll(all: Boolean) = local.update { it.copy(all = all) }

    /** Refreshes apk's index and lists newer versions (network, so only when asked). */
    fun checkUpgrades() {
        if (apkBusy()) return
        local.update { it.copy(checkingUpgrades = true, upgradesError = null) }
        viewModelScope.launch {
            val result = runCatchingCancellable { source.upgrades() }
            local.update { it.copy(checkingUpgrades = false, upgrades = result.getOrNull() ?: it.upgrades, upgradesError = result.exceptionOrNull()?.let { e -> e.engineText().toUiText() }) }
        }
    }

    /** `apk del` for a package the user installed, then reads the list again. */
    fun uninstall(name: String) {
        val pkg = local.value.packages?.firstOrNull { it.name == name } ?: return
        if (apkBusy() || !pkg.userInstalled) return
        local.update { it.copy(uninstalling = name) }
        viewModelScope.launch {
            val message = try {
                source.uninstall(name)
                LinuxHealthUiState.Message(UiText.Res(R.string.workspace_packages_removed, name))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LinuxHealthUiState.Message(UiText.Res(R.string.workspace_packages_remove_failed, name, e.engineText().toUiText()), problem = true)
            }
            local.update { it.copy(uninstalling = null, message = message) }
            load()
        }
    }

    fun messageShown() = local.update { it.copy(message = null) }
}
