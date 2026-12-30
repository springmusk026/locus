package dev.locus.feature.workspace.linux

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.locus.core.data.linux.InstallEstimate
import dev.locus.core.data.linux.LinuxOperation
import dev.locus.core.data.linux.LinuxPackage
import dev.locus.core.data.linux.LinuxPanel
import dev.locus.core.data.linux.LinuxUpdateReport
import dev.locus.core.data.linux.PackageState
import dev.locus.core.designsystem.LocusScreen
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.screenContentPadding
import dev.locus.core.linux.AndroidKillNotice
import dev.locus.core.linux.EngineText
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.feature.workspace.WithViewModels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/** Workspace → Linux in every state, and Workspace's row about it (docs/design/linux-setup.md). */
class LinuxPageScreenshots : ScreenshotTest() {
    @get:Rule
    val main = MainDispatcherRule()

    private val scope = CoroutineScope(SupervisorJob())

    @After
    fun tearDown() = scope.cancel()

    private val mb = 1024L * 1024
    private val picked = setOf(LinuxPackage.Python, LinuxPackage.Git)

    private fun service(id: String, command: String) =
        LinuxEnvironment.ServiceStatus(id, command, running = true, lostOnRestart = false, startedAt = 0, exitCode = null, autostart = false)

    private val ready = LinuxUiState(
        LinuxPanel.Installed("3.24.3", 612 * mb, emptyList(), killed = null),
        packages = mapOf(LinuxPackage.Python to PackageState.Installed, LinuxPackage.Git to PackageState.Installed),
    )
    private val panel = ready.panel as LinuxPanel.Installed
    private val busy = ready.copy(
        panel = panel.copy(services = listOf(service("docs-site", "npx serve -l 8080 site/"), service("price-bot", "python3 scrape_prices.py --every 1h --stores north,harbour")), updateTo = "3.25.0"),
        selected = setOf(LinuxPackage.Node),
    )
    private val notInstalled = LinuxUiState(LinuxPanel.NotInstalled(InstallEstimate.of(picked)), selected = picked)
    private val working = LinuxUiState(LinuxPanel.Working(LinuxOperation.Install, EngineText.Plain("Downloading Alpine Linux, 2.6 of 4.0 MB"), 0.65f, cancellable = true))
    private val failed = LinuxUiState(LinuxPanel.Failed(EngineText.Plain("Couldn't download Alpine Linux: no internet connection.")))
    private val killed = ready.copy(panel = panel.copy(killed = AndroidKillNotice("service docs-site", System.currentTimeMillis() - 5 * 60_000, AndroidKillNotice.Kind.Service, "docs-site")))
    private val error = ready.copy(error = EngineText.Plain("apk couldn't install Node.js.\nERROR: unable to select packages"))
    private val pending = ready.copy(
        update = LinuxUpdateReport("3.24.3", "3.25.0", reinstalled = listOf("git"), failed = emptyList(), pending = listOf("python3", "Claude"), backup = null, backedUp = emptyList(), finished = false),
    )
    private val unavailable = LinuxUiState(LinuxPanel.Unavailable(EngineText.Plain("Linux needs a 64-bit ARM phone.")))

    private fun page(state: LinuxUiState): @Composable () -> Unit {
        val g = TestGraph(scope, dispatcher = Dispatchers.Unconfined)
        val vm = main.own(LinuxViewModel(g.linuxSetup, g.linux, g.settingsRepository, g.io) {})
        return { LocusScreen("Linux", onBack = {}, largeTitle = true) { LinuxPage(screenContentPadding(it), onOpenTerminal = {}, onOpenHealth = {}, vm, state) } }
    }

    /** The screen as the app opens it, over a phone without Linux. */
    @Test
    fun asAScreen() {
        val g = TestGraph(scope, dispatcher = Dispatchers.Unconfined)
        val vm = main.own(LinuxViewModel(g.linuxSetup, g.linux, g.settingsRepository, g.io) {})
        snap("linux-screen", heightDp = 1000) { WithViewModels(vm) { LinuxRoute(onBack = {}, onOpenTerminal = {}, onOpenHealth = {}) } }
    }

    @Test
    fun notInstalled() = snap("linux-page-not-installed", heightDp = 1000, variants = Variant.look, content = page(notInstalled))

    @Test
    fun working() = snap("linux-page-working", heightDp = 700, variants = Variant.look, content = page(working))

    @Test
    fun failed() = snap("linux-page-failed", heightDp = 700, variants = Variant.look, content = page(failed))

    @Test
    fun unavailable() = snap("linux-page-unavailable", heightDp = 500, content = page(unavailable))

    @Test
    fun ready() = snap("linux-page-ready", heightDp = 1200, variants = Variant.look, content = page(ready))

    @Test
    fun programsAndUpdate() = snap("linux-page-programs", heightDp = 1600, variants = Variant.look + Variant.Light700, content = page(busy))

    @Test
    fun killed() = snap("linux-page-killed", heightDp = 1200, variants = Variant.look, content = page(killed))

    @Test
    fun operationError() = snap("linux-page-error", heightDp = 1000, content = page(error))

    @Test
    fun updateToFinish() = snap("linux-page-update-pending", heightDp = 1000, content = page(pending))

    /** The row in each state, one under the other. */
    private val rows: @Composable () -> Unit = {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.padding(Spacing.lg)) {
                listOf(notInstalled, working, failed, ready, busy, killed, error, pending, unavailable).forEach { LinuxStateRow(it, {}, Modifier.padding(bottom = Spacing.md)) }
            }
        }
    }

    @Test
    fun rows() = snap("linux-rows", heightDp = 1100, variants = Variant.look, content = rows)

    @Test
    @Config(qualifiers = "+ar")
    fun arabic() {
        snap("linux-rows-ar", heightDp = 1100, variants = listOf(Variant.Light360), content = rows)
        snap("linux-page-programs-ar", heightDp = 1600, variants = listOf(Variant.Light360), content = page(busy))
        snap("linux-page-not-installed-ar", heightDp = 1100, variants = listOf(Variant.Light360), content = page(notInstalled))
    }
}
