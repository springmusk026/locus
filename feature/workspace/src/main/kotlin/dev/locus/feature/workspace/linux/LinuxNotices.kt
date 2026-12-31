package dev.locus.feature.workspace.linux

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.linux.LinuxPackage
import dev.locus.core.data.linux.LinuxPanel
import dev.locus.core.data.linux.PackageReinstallRun
import dev.locus.core.data.linux.PackageState
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.FixWithAgentButton
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.codeSpans
import dev.locus.core.designsystem.relativeTime
import dev.locus.core.designsystem.rememberFixWithAgent
import dev.locus.core.linux.AndroidKill
import dev.locus.core.linux.EngineText
import dev.locus.core.model.FixRequest
import dev.locus.feature.workspace.R

/** What needs the person, above Linux itself: a failed operation, an update to finish or read, a program Android stopped. */
internal fun LazyListScope.linuxNotices(panel: LinuxPanel.Installed, state: LinuxUiState, viewModel: LinuxViewModel) {
    val gap = Modifier.padding(bottom = Spacing.md)
    state.error?.let { item(key = "error") { OperationError(it, state.packages, state.packagesRun, gap) } }
    state.update?.let { report ->
        val updates = viewModel.updates
        item(key = "report") { UpdateReport(report, busy = false, onFinish = updates::finish, onDismiss = updates::dismiss, gap, onTryAgain = updates::tryAgain) }
    }
    panel.killed?.let { kill ->
        item(key = "killed") { KillNotice(kill.whatText.asString(), relativeTime(kill.at), viewModel::dismissKill, gap) }
    }
}

/**
 * The last operation's error, with "Fix with …" where the app offers it (docs/design/fix-with-agent.md).
 * After a package reinstall ([again]), the request names the apk packages that didn't come back.
 */
@Composable
private fun OperationError(error: EngineText, packages: Map<LinuxPackage, PackageState>, again: PackageReinstallRun?, modifier: Modifier = Modifier) {
    val text = error.asString()
    val failed = packages.mapNotNull { (p, s) -> (s as? PackageState.Failed)?.let { p to it.detail.asString() } }.toMap()
    val apk = again?.let { LinuxFix.notBack(it) }.orEmpty()
    val fix = rememberFixWithAgent(if (failed.isEmpty() && apk.isEmpty()) FixRequest.Kind.LINUX_SETUP else FixRequest.Kind.PACKAGES)
    StateSurface(Tone.Critical, modifier, quietEnd = fix != null) {
        StateHeader(stringResource(R.string.workspace_linux_error_title), Tone.Critical, icon = LocusIcons.Alert)
        Text(text, Modifier.padding(top = Spacing.md), style = LocusType.rowSupporting)
        if (fix != null) {
            val request = {
                val what = text.lineSequence().first()
                if (apk.isNotEmpty()) LinuxFix.packagesFailed(what, text, apk) else LinuxFix.operationFailed(what, text, failed)
            }
            FixWithAgentButton(fix, request, Modifier.align(Alignment.CenterHorizontally))
        }
    }
}

/** Android killed a Linux process in the background: why, and how to stop it (from [AndroidKill]). */
@Composable
private fun KillNotice(what: String, whenText: String, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val uri = LocalUriHandler.current
    StateSurface(Tone.Caution, modifier) {
        StateHeader(stringResource(R.string.workspace_linux_kill_title), Tone.Caution, icon = LocusIcons.Alert)
        Text(
            codeSpans(stringResource(R.string.workspace_linux_kill_message, what, whenText.lowercase(), AndroidKill.reasonText.asString(), AndroidKill.fixText.asString())),
            Modifier.padding(top = Spacing.md), style = LocusType.rowSupporting,
        )
        JoinedButtons(
            ButtonSpec(stringResource(R.string.workspace_linux_kill_dismiss), onDismiss),
            ButtonSpec(stringResource(R.string.workspace_linux_kill_fix), { runCatching { uri.openUri(AndroidKill.HELP_URL) } }),
            Modifier.fillMaxWidth().padding(top = Spacing.lg),
        )
    }
}
