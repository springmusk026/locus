package dev.locus.feature.workspace.linux

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.locus.core.data.linux.LinuxUpdatePreview
import dev.locus.core.data.linux.LinuxUpdateReport
import dev.locus.core.data.linux.ReinstallFailure
import dev.locus.core.data.linux.ReinstallProblem
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.Spacing
import dev.locus.core.screenshot.ScreenshotTest
import org.junit.Test

/**
 * The Linux card's update parts (docs/design/linux-setup.md, "Updates keep your home"): the update on
 * offer, the sheet before it (read, still reading, couldn't read), and the summary after (all back,
 * some missing, some still to install).
 */
class LinuxUpdateViewsScreenshots : ScreenshotTest() {

    private val preview = LinuxUpdatePreview(
        from = "3.24.3",
        to = "3.25.0",
        packages = listOf("git", "python3", "py3-pip", "htop", "ripgrep", "postgresql16"),
        agents = listOf("Claude", "Codex"),
        backedUp = listOf("etc", "usr/local", "opt", "var/lib"),
    )

    private val report = LinuxUpdateReport(
        from = "3.24.3",
        to = "3.25.0",
        reinstalled = listOf("git", "python3", "htop", "Claude"),
        failed = emptyList(),
        pending = emptyList(),
        backup = "/root/locus-backup/2026-12-17-142301-4f9a2c",
        backedUp = listOf("etc", "usr/local"),
        finished = true,
    )

    @Composable
    private fun InCard(content: @Composable () -> Unit) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            LocusCard(Modifier.padding(Spacing.lg)) {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) { content() }
            }
        }
    }

    @Test
    fun available() = snap("linux-update-available", heightDp = 600) {
        InCard { UpdateAvailableBanner("3.24.3", "3.25.0", onUpdate = {}) }
    }

    @Test
    fun sheet() = snap("linux-update-sheet", heightDp = 1200) {
        UpdateSheetView(UpdateSheet(update = true, preview = preview), to = "3.25.0", onConfirm = {}, onDismiss = {})
    }

    @Test
    fun sheetReinstallNothingAdded() = snap("linux-reinstall-sheet-nothing-added", heightDp = 800) {
        UpdateSheetView(UpdateSheet(update = false, preview = preview.copy(to = "3.24.3", packages = emptyList(), agents = emptyList())), to = "3.24.3", onConfirm = {}, onDismiss = {})
    }

    @Test
    fun sheetLoading() = snap("linux-update-sheet-loading", heightDp = 600) {
        UpdateSheetView(UpdateSheet(update = true), to = "3.25.0", onConfirm = {}, onDismiss = {})
    }

    @Test
    fun sheetUnreadable() = snap("linux-update-sheet-unreadable", heightDp = 600) {
        UpdateSheetView(UpdateSheet(update = true, failed = true), to = "3.25.0", onConfirm = {}, onDismiss = {})
    }

    @Test
    fun reportDone() = snap("linux-update-report", heightDp = 700) {
        InCard { UpdateReportBanner(report, busy = false, onFinish = {}, onDismiss = {}) }
    }

    @Test
    fun reportSomeMissing() = snap("linux-update-report-missing", heightDp = 1000) {
        InCard {
            UpdateReportBanner(
                report.copy(
                    failed = listOf(
                        ReinstallFailure("postgresql15", ReinstallProblem.Missing),
                        ReinstallFailure("Kiro", ReinstallProblem.Failed, "curl: (6) Could not resolve host"),
                    ),
                ),
                busy = false,
                onFinish = {},
                onDismiss = {},
            )
        }
    }

    @Test
    fun reportPending() = snap("linux-update-report-pending", heightDp = 700) {
        InCard {
            UpdateReportBanner(
                report.copy(reinstalled = emptyList(), pending = listOf("git", "python3", "Claude"), finished = false),
                busy = false,
                onFinish = {},
                onDismiss = {},
            )
        }
    }

    @Test
    fun reinstalled() = snap("linux-reinstall-report", heightDp = 700) {
        InCard { UpdateReportBanner(report.copy(to = "3.24.3"), busy = false, onFinish = {}, onDismiss = {}) }
    }
}
