package dev.locus.feature.workspace.linux

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.locus.core.data.R as DataR
import dev.locus.core.data.linux.LinuxUpdateReport
import dev.locus.core.data.linux.MeteredDownload
import dev.locus.core.data.linux.MissingPackage
import dev.locus.core.data.linux.PackageReinstallRun
import dev.locus.core.data.linux.ReinstallFailure
import dev.locus.core.data.linux.ReinstallProblem
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.Spacing
import dev.locus.core.linux.EngineText
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.feature.workspace.linux.health.MissingPackagesSection
import dev.locus.feature.workspace.linux.health.MissingState
import org.junit.Test

/**
 * Packages that should be installed and aren't (docs/design/linux-setup.md, "Updates keep your home"):
 * the packages screen's Missing section (with reasons, while reinstalling, after a partial failure,
 * offline), the question on a metered connection, and a finished update summary with Try again.
 */
class LinuxMissingScreenshots : ScreenshotTest() {

    private val missing = MissingState(
        packages = listOf(
            MissingPackage("ripgrep"),
            MissingPackage("postgresql15", ReinstallFailure("postgresql15", ReinstallProblem.Missing)),
            MissingPackage("texlive-full", ReinstallFailure("texlive-full", ReinstallProblem.TimedOut)),
            MissingPackage("htop", ReinstallFailure("htop", ReinstallProblem.Failed, "ERROR: htop-3.3.0-r0: BAD signature")),
            MissingPackage("jq", ReinstallFailure("jq", ReinstallProblem.Locked)),
            MissingPackage("so:libssl.so.3"),
        ),
        release = "3.25.0",
    )

    @Composable
    private fun Page(content: @Composable () -> Unit) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.padding(vertical = Spacing.sm)) { content() }
        }
    }

    @Test
    fun withReasons() = snap("linux-packages-missing", heightDp = 1100) {
        Page { MissingPackagesSection(missing, onReinstall = {}, onReinstallAll = {}) }
    }

    @Test
    fun reinstalling() = snap("linux-packages-missing-reinstalling", heightDp = 1100) {
        val names = missing.packages.map { it.name }
        val run = PackageReinstallRun(names, running = true, done = setOf("ripgrep"))
        Page {
            MissingPackagesSection(
                missing.copy(run = run, phase = EngineText.Res(DataR.string.data_linux_phase_reinstalling_package, "postgresql15", 2, 5), progress = 0.2f),
                onReinstall = {},
                onReinstallAll = {},
            )
        }
    }

    @Test
    fun partialFailure() = snap("linux-packages-missing-partial", heightDp = 900) {
        val run = PackageReinstallRun(listOf("ripgrep", "postgresql15", "htop"), running = false, done = setOf("ripgrep", "htop"), failed = mapOf("postgresql15" to "missing"))
        Page {
            MissingPackagesSection(
                MissingState(listOf(MissingPackage("postgresql15", ReinstallFailure("postgresql15", ReinstallProblem.Missing))), run = run, release = "3.25.0"),
                onReinstall = {},
                onReinstallAll = {},
            )
        }
    }

    @Test
    fun offline() = snap("linux-packages-missing-offline", heightDp = 1100) {
        val run = PackageReinstallRun(missing.packages.map { it.name }, running = false, error = EngineText.Res(DataR.string.data_linux_update_unreachable))
        Page { MissingPackagesSection(missing.copy(run = run), onReinstall = {}, onReinstallAll = {}) }
    }

    @Test
    fun meteredPackages() = snap("linux-metered-sheet-packages", heightDp = 600) {
        MeteredSheet(MeteredDownload(MeteredDownload.Kind.Packages, packages = 3, agents = 1), onContinue = {}, onDismiss = {})
    }

    @Test
    fun meteredUpdate() = snap("linux-metered-sheet-update", heightDp = 600) {
        MeteredSheet(MeteredDownload(MeteredDownload.Kind.Update, packages = 6, agents = 2), onContinue = {}, onDismiss = {})
    }

    @Test
    fun reportTryAgain() = snap("linux-update-report-try-again", heightDp = 1000) {
        val report = LinuxUpdateReport(
            from = "3.24.3",
            to = "3.25.0",
            reinstalled = listOf("git", "python3", "Claude"),
            failed = listOf(
                ReinstallFailure("postgresql15", ReinstallProblem.Missing),
                ReinstallFailure("texlive-full", ReinstallProblem.TimedOut),
            ),
            pending = emptyList(),
            backup = "/root/locus-backup/2026-12-19-142301-4f9a2c",
            backedUp = listOf("etc", "usr/local"),
            finished = true,
            failedPackages = listOf("postgresql15", "texlive-full"),
        )
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            LocusCard(Modifier.padding(Spacing.lg)) {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    UpdateReportBanner(report, busy = false, onFinish = {}, onDismiss = {}, onTryAgain = {})
                }
            }
        }
    }
}
