package dev.locus.feature.workspace.linux

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.linux.InstallEstimate
import dev.locus.core.data.linux.MeteredDownload
import dev.locus.core.data.linux.MeteredGate
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.SheetFor
import dev.locus.feature.workspace.R

/**
 * Before Linux downloads packages again on a metered connection (docs/design/linux-setup.md, "Updates
 * keep your home"): what would come over it, with Continue and Not now.
 */
@Composable
internal fun MeteredSheet(ask: MeteredDownload, onContinue: () -> Unit, onDismiss: () -> Unit) {
    ConfirmSheet(
        title = stringResource(R.string.workspace_linux_metered_title),
        message = meteredMessage(ask),
        confirmLabel = stringResource(R.string.workspace_linux_metered_continue),
        dismissLabel = stringResource(dev.locus.core.designsystem.R.string.common_not_now),
        onConfirm = onContinue,
        onDismiss = onDismiss,
    )
}

/** [gate]'s question, while one is open. */
@Composable
internal fun MeteredQuestion(gate: MeteredGate) {
    val ask by gate.asking.collectAsStateWithLifecycle()
    SheetFor(ask) { MeteredSheet(it, onContinue = gate::accept, onDismiss = gate::dismiss) }
}

@Composable
private fun meteredMessage(ask: MeteredDownload): String {
    val mb = InstallEstimate.BASE_DOWNLOAD_MB
    val what = what(ask.packages, ask.agents)
    return when (ask.kind) {
        MeteredDownload.Kind.Packages -> what?.let { stringResource(R.string.workspace_linux_metered_put_back, it) }
            ?: stringResource(R.string.workspace_linux_metered_put_back_unknown)
        MeteredDownload.Kind.Update -> what?.let { stringResource(R.string.workspace_linux_metered_update_with, mb, it) }
            ?: stringResource(R.string.workspace_linux_metered_update_only, mb)
        MeteredDownload.Kind.Reinstall -> what?.let { stringResource(R.string.workspace_linux_metered_reinstall_with, mb, it) }
            ?: stringResource(R.string.workspace_linux_metered_reinstall_only, mb)
    }
}

/** "3 packages and 1 coding agent", "2 packages", "1 coding agent"; null when there's neither. */
@Composable
private fun what(packages: Int, agents: Int): String? {
    val p = pluralStringResource(R.plurals.workspace_linux_metered_count_packages, packages, packages).takeIf { packages > 0 }
    val a = pluralStringResource(R.plurals.workspace_linux_metered_count_agents, agents, agents).takeIf { agents > 0 }
    return if (p != null && a != null) stringResource(R.string.workspace_linux_metered_and, p, a) else p ?: a
}
