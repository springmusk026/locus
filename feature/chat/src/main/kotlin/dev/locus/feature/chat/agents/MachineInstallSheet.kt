package dev.locus.feature.chat.agents

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.WorkingStatusLine
import dev.locus.feature.chat.R

/** An install on a machine: running with its output live, then how it ended and what's next. */
@Composable
internal fun MachineInstallSheet(
    spec: ExternalAgentSpec,
    alias: String,
    install: AgentInstall,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onRetry: () -> Unit,
    /** After it's done: sign in there, or start a chat; null where the chat goes on by itself. */
    onSignIn: (() -> Unit)? = null,
    onStartChat: (() -> Unit)? = null,
) {
    val result = install.result
    val signIn = onSignIn.takeIf { install.signedIn == false && spec.login != null && !spec.signInOptional }
    val step = installStep(result, signIn, onStartChat, onCancel, onDismiss)
    LocusSheet(
        title = installTitle(spec, result),
        subtitle = stringResource(R.string.agents_where_on_machine, alias),
        onDismiss = onDismiss,
        dismissible = result != null,
        action = stringResource(step.label),
        actionTone = if (result == null) Tone.Critical else Tone.Brand,
        onAction = step.go,
    ) {
        when (result) {
            null -> WorkingStatusLine(stringResource(R.string.agents_machine_installing, alias), maxLines = 2)
            AgentInstall.Result.DONE -> Says(stringResource(if (signIn != null) R.string.agents_install_done_sign_in else R.string.agents_install_done, spec.name))
            AgentInstall.Result.CANCELLED -> if (!install.mayStillRun) Says(stringResource(R.string.agents_install_cancelled_body))
            else -> Banner(failureText(spec, alias, install), Tone.Critical, actionsBelow = true) {
                TextButton(onClick = { onDismiss(); onRetry() }) { Text(stringResource(R.string.agents_try_again)) }
            }
        }
        if (install.mayStillRun) Banner(stringResource(R.string.agents_machine_may_run, alias), Tone.Caution)
        SectionLabel(stringResource(R.string.agents_machine_command))
        CommandBlock(spec.desktopInstall, wrap = true)
        if (install.log.isNotBlank()) InstallOutput(install.log)
    }
}

@Composable
private fun installTitle(spec: ExternalAgentSpec, result: AgentInstall.Result?): String = when (result) {
    null -> stringResource(R.string.agents_installing, spec.name)
    AgentInstall.Result.DONE -> stringResource(R.string.agents_installed_title, spec.name)
    AgentInstall.Result.CANCELLED -> stringResource(R.string.agents_install_cancelled)
    else -> stringResource(R.string.agents_install_failed, spec.name)
}

private class InstallStep(val label: Int, val go: () -> Unit)

/** The sheet's one main action: Cancel while it runs, then Sign in or Start chat once it's there, else Done. */
private fun installStep(result: AgentInstall.Result?, signIn: (() -> Unit)?, startChat: (() -> Unit)?, cancel: () -> Unit, dismiss: () -> Unit): InstallStep = when {
    result == null -> InstallStep(R.string.agents_cancel, cancel)
    result == AgentInstall.Result.DONE && signIn != null -> InstallStep(R.string.agents_sign_in) { dismiss(); signIn() }
    result == AgentInstall.Result.DONE && startChat != null -> InstallStep(R.string.agents_start_chat) { dismiss(); startChat() }
    else -> InstallStep(R.string.agents_done, dismiss)
}

/** Why it failed, as far as Locus can tell, and what helps; the machine's own words are in the output under it. */
@Composable
private fun failureText(spec: ExternalAgentSpec, alias: String, install: AgentInstall): String {
    val code = install.exitCode
    val missing = missingTool(install.log)
    return when {
        "EACCES" in install.log -> stringResource(R.string.agents_machine_hint_eacces, alias)
        missing != null -> stringResource(R.string.agents_machine_hint_missing, missing, alias)
        code == null -> stringResource(R.string.agents_machine_install_cut)
        code == 0 -> stringResource(R.string.agents_machine_install_not_found, spec.name, alias)
        else -> stringResource(R.string.agents_machine_install_exit, code)
    }
}

private val NEEDED = listOf("npm", "curl", "unzip")

/** The program an installer said it couldn't find ("npm: command not found", "curl: not found", "unzip is required"). Pure. */
internal fun missingTool(log: String): String? = NEEDED.firstOrNull { tool ->
    log.lineSequence().any { line -> Regex("(^|[\\s:'\"`])$tool['\"`]?(: command)?:? (not found|is required|is not installed)|not found: $tool\\b").containsMatchIn(line) }
}
