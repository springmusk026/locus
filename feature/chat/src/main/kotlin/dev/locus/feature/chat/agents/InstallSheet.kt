package dev.locus.feature.chat.agents

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.feature.chat.R

/** An install in progress: the step it's on and the end of its output; then Done, or what failed. */
@Composable
internal fun InstallSheet(spec: ExternalAgentSpec, install: AgentInstall, actions: AgentsActions, onSignInAgent: (() -> Unit)? = null) {
    val result = install.result
    LocusSheet(
        title = installTitle(spec, result),
        subtitle = if (result == null) stringResource(R.string.agents_install_step, install.step, install.total) else null,
        onDismiss = actions.onDismissInstall,
        // While the install runs the sheet stays (it has Cancel); hiding it without closing blocked every tap.
        dismissible = result != null,
        action = stringResource(if (result == null) R.string.agents_cancel else R.string.agents_done),
        actionTone = if (result == null) Tone.Critical else Tone.Brand,
        onAction = { if (result == null) actions.onCancelInstall() else actions.onDismissInstall() },
    ) {
        InstallOutcome(spec, install, actions)
        if (result == AgentInstall.Result.DONE && spec.login != null && onSignInAgent != null) {
            // The sign-in sheet, not the terminal.
            Button(onClick = { actions.onDismissInstall(); onSignInAgent() }) { Text(stringResource(R.string.agents_sign_in)) }
        } else if (result == AgentInstall.Result.DONE && spec.signIn != null && spec.login == null) {
            Button(onClick = { actions.onDismissInstall(); actions.onSignIn(spec.signIn.orEmpty()) }) {
                Text(stringResource(R.string.agents_sign_in_terminal))
            }
        }
        if (install.log.isNotBlank()) {
            SectionLabel(stringResource(R.string.agents_install_output))
            CommandBlock(install.log.lines().takeLast(LOG_LINES).joinToString("\n"))
        }
    }
}

@Composable
private fun installTitle(spec: ExternalAgentSpec, result: AgentInstall.Result?): String = when (result) {
    null -> stringResource(R.string.agents_installing, spec.name)
    AgentInstall.Result.DONE -> stringResource(R.string.agents_installed_title, spec.name)
    AgentInstall.Result.CANCELLED -> stringResource(R.string.agents_install_cancelled)
    else -> stringResource(R.string.agents_install_failed, spec.name)
}

/** The progress meter while it runs, then how it went. */
@Composable
private fun InstallOutcome(spec: ExternalAgentSpec, install: AgentInstall, actions: AgentsActions) {
    when (install.result) {
        null -> Meter(install.step.toFloat() / install.total.coerceAtLeast(1), contentDescription = stringResource(R.string.agents_install_step, install.step, install.total))
        AgentInstall.Result.DONE -> SupportingText(
            if (spec.signIn != null || spec.login != null) stringResource(R.string.agents_install_done_sign_in, spec.name) else stringResource(R.string.agents_install_done, spec.name),
            style = LocusType.rowSupporting,
        )
        AgentInstall.Result.LINUX_MISSING -> Banner(stringResource(R.string.agents_linux_missing_body), Tone.Critical) {
            TextButton(onClick = { actions.onDismissInstall(); actions.onOpenLinux() }) { Text(stringResource(R.string.agents_set_up_linux)) }
        }
        AgentInstall.Result.FAILED -> Banner(stringResource(R.string.agents_install_failed_body), Tone.Critical) {
            TextButton(onClick = { actions.onDismissInstall(); actions.onInstall(spec.id) }) { Text(stringResource(R.string.agents_try_again)) }
        }
        AgentInstall.Result.CANCELLED -> SupportingText(stringResource(R.string.agents_install_cancelled_body), style = LocusType.rowSupporting)
    }
}

/** Lines of install output shown: the end, where an error is. */
private const val LOG_LINES = 14
