package dev.locus.feature.chat.agents

import android.content.ClipData
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.FixWithAgentButton
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.FixRequest
import dev.locus.feature.chat.R
import kotlinx.coroutines.launch

/**
 * An install in progress: the step it's on and the end of its output; then what's next. Done and signed in
 * already: Start chat. Done and not: Sign in, with Done beside it as a text button so the two don't compete.
 * Done, not signed in, and it needs no sign-in ([ExternalAgentSpec.signInOptional]): Start chat, with signing in to a
 * provider as a text button.
 */
@Composable
internal fun InstallSheet(
    spec: ExternalAgentSpec,
    install: AgentInstall,
    actions: AgentsActions,
    onSignInAgent: (() -> Unit)? = null,
    onStartChat: (() -> Unit)? = null,
) {
    val result = install.result
    val next = if (result == AgentInstall.Result.DONE) nextStep(spec, install, actions, onSignInAgent, onStartChat) else null
    LocusSheet(
        title = installTitle(spec, result),
        subtitle = if (result == null) stringResource(R.string.agents_install_step, install.step, install.total) else null,
        onDismiss = actions.onDismissInstall,
        // While the install runs the sheet stays (it has Cancel); hiding it without closing blocked every tap.
        dismissible = result != null,
        action = next?.first ?: stringResource(if (result == null) R.string.agents_cancel else R.string.agents_done),
        actionTone = if (result == null) Tone.Critical else Tone.Brand,
        onAction = next?.second ?: { if (result == null) actions.onCancelInstall() else actions.onDismissInstall() },
    ) {
        InstallOutcome(spec, install, actions)
        val optional = install.result == AgentInstall.Result.DONE && optionalSignIn(spec, install)
        if (next != null || optional) {
            Row {
                if (next != null) TextButton(onClick = actions.onDismissInstall) { Text(stringResource(R.string.agents_done)) }
                if (optional) OptionalSignInButton(spec, actions, onSignInAgent)
            }
        }
        if (install.log.isNotBlank()) InstallOutput(install.log)
    }
}

/** After a finished install, the sheet's main action and what it does: sign in, or start a chat once signed in; null: Done. */
@Composable
private fun nextStep(
    spec: ExternalAgentSpec,
    install: AgentInstall,
    actions: AgentsActions,
    onSignInAgent: (() -> Unit)?,
    onStartChat: (() -> Unit)?,
): Pair<String, () -> Unit>? = when {
    install.signedIn == true || optionalSignIn(spec, install) || (spec.login == null && spec.signIn == null) ->
        onStartChat?.let { start -> stringResource(R.string.agents_start_chat) to { actions.onDismissInstall(); start() } }
    // The sign-in sheet, not the terminal.
    spec.login != null && onSignInAgent != null -> stringResource(R.string.agents_sign_in) to { actions.onDismissInstall(); onSignInAgent() }
    spec.login == null && spec.signIn != null -> stringResource(R.string.agents_sign_in_terminal) to { actions.onDismissInstall(); actions.onSignIn(spec.signIn.orEmpty()) }
    else -> null
}

/** Done and not signed in, for an agent that works without a sign-in: signing in is offered, not the next step. */
private fun optionalSignIn(spec: ExternalAgentSpec, install: AgentInstall): Boolean =
    spec.signInOptional && install.signedIn != true && (spec.login != null || spec.signIn != null)

/** "Sign in to a provider", the sign-in sheet or the terminal, beside Done. */
@Composable
private fun OptionalSignInButton(spec: ExternalAgentSpec, actions: AgentsActions, onSignInAgent: (() -> Unit)?) {
    val sheet = spec.login != null && onSignInAgent != null
    if (!sheet && spec.signIn == null) return
    TextButton(onClick = { actions.onDismissInstall(); if (sheet) onSignInAgent?.invoke() else actions.onSignIn(spec.signIn.orEmpty()) }) {
        Text(stringResource(R.string.agents_sign_in_provider))
    }
}

/** The install's output, live: its last lines, newest at the bottom, with Show all and Copy. */
@Composable
internal fun InstallOutput(log: String) {
    var all by rememberSaveable { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val clipLabel = stringResource(R.string.agents_install_output)
    val lines = log.lines()
    SectionLabel(stringResource(R.string.agents_install_output))
    CommandBlock(if (all) log else lines.takeLast(LOG_LINES).joinToString("\n"), wrap = true)
    Row {
        if (lines.size > LOG_LINES) {
            TextButton(onClick = { all = !all }) { Text(stringResource(if (all) R.string.agents_output_show_less else R.string.agents_output_show_all)) }
        }
        TextButton(onClick = { scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(clipLabel, log))) } }) {
            Text(stringResource(R.string.external_output_copy))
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
            if ((spec.signIn != null || spec.login != null) && !optionalSignIn(spec, install)) stringResource(R.string.agents_install_done_sign_in, spec.name) else stringResource(R.string.agents_install_done, spec.name),
            style = LocusType.rowSupporting,
        )
        AgentInstall.Result.LINUX_MISSING -> Banner(stringResource(R.string.agents_linux_missing_body), Tone.Critical) {
            TextButton(onClick = { actions.onDismissInstall(); actions.onOpenLinux() }) { Text(stringResource(R.string.agents_set_up_linux)) }
        }
        AgentInstall.Result.FAILED -> {
            val what = stringResource(R.string.agents_install_failed, spec.name)
            val gone = install.hostId == null && install.exitCode == ExternalAgentSpec.GONE_EXIT
            Banner(if (gone) stringResource(R.string.agents_install_gone, spec.name) else stringResource(R.string.agents_install_failed_body), Tone.Critical, actionsBelow = true) {
                TextButton(onClick = { actions.onDismissInstall(); actions.onInstall(spec.id) }) { Text(stringResource(R.string.agents_try_again)) }
                // A new chat with a draft about it (docs/design/fix-with-agent.md); the sheet closes so the chat is in front.
                FixWithAgentButton(FixRequest.Kind.AGENT_INSTALL, { actions.onDismissInstall(); installFixRequest(spec, install, what) })
            }
        }
        AgentInstall.Result.CANCELLED -> SupportingText(stringResource(R.string.agents_install_cancelled_body), style = LocusType.rowSupporting)
    }
}

/** What "Fix with …" says about a failed install: the step that failed, its exit code and the output so far. */
internal fun installFixRequest(spec: ExternalAgentSpec, install: AgentInstall, what: String) = FixRequest(
    kind = FixRequest.Kind.AGENT_INSTALL,
    what = what,
    command = spec.phoneInstall?.getOrNull(install.step - 1)?.command,
    exitCode = install.exitCode,
    log = install.log,
    agentId = spec.id,
)

/** Lines of install output shown: the end, where an error is. */
private const val LOG_LINES = 12
