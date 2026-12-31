package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.joinSentences
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.feature.chat.R

/**
 * The agent needs a sign-in: why (Locus found no sign-in file, the agent said so, or it stopped
 * answering), and the way on. That's the sign-in sheet (on the phone it opens by itself; Sign in
 * opens it again; on a computer only Sign in does); an agent without one keeps its ACP methods and the terminal, and on a computer the command.
 * The message that was waiting goes once signed in.
 */
@Composable
internal fun SignInBanner(header: ExternalChatHeader, phase: ExternalPhase.SignIn, waiting: Boolean, actions: ExternalChatActions, sheets: DockSheets, modifier: Modifier = Modifier) {
    val name = header.spec.name
    val ssh = header.where as? ExternalWhere.Ssh
    val sheet = if (ssh == null) header.spec.login != null else header.signsInOnMachine
    val why = signInWhy(header, phase)
    val body = if (waiting) joinSentences(listOf(why, stringResource(R.string.external_sign_in_then_sends))) else why
    Column(modifier) {
        Banner(
            text = body,
            tone = Tone.Caution,
            modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs),
            title = stringResource(R.string.external_sign_in_title, name),
            actionsBelow = true,
        ) {
            SignInBannerActions(ssh != null && !sheet, sheet, phase, actions, sheets)
        }
    }
}

/** Why the agent needs a sign-in, in a sentence. */
@Composable
private fun signInWhy(header: ExternalChatHeader, phase: ExternalPhase.SignIn): String {
    val name = header.spec.name
    val ssh = header.where as? ExternalWhere.Ssh
    return when {
        ssh != null -> stringResource(R.string.external_sign_in_machine, name, ssh.hostLabel)
        // Locus found no sign-in, or the agent itself said so (auth/status).
        phase.why == ExternalPhase.SignIn.Why.NO_CREDENTIAL || phase.why == ExternalPhase.SignIn.Why.AGENT_SAID -> stringResource(R.string.external_sign_in_missing, name)
        phase.why == ExternalPhase.SignIn.Why.NO_FREE_MODELS -> stringResource(R.string.external_sign_in_no_free_models, name)
        phase.why == ExternalPhase.SignIn.Why.TIMED_OUT -> stringResource(R.string.external_sign_in_timed_out, name)
        header.spec.login != null || phase.terminal == null -> stringResource(R.string.external_sign_in_methods, name)
        else -> stringResource(R.string.external_sign_in_terminal_body, name)
    }
}

/** How to sign in ([machine]: by hand on the computer; [sheet]: the sign-in sheet; else ACP methods and the terminal), then go on. */
@Composable
private fun SignInBannerActions(machine: Boolean, sheet: Boolean, phase: ExternalPhase.SignIn, actions: ExternalChatActions, sheets: DockSheets) {
    val wide = Modifier.fillMaxWidth()
    Column(wide.padding(top = Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        when {
            machine -> MainButton(stringResource(R.string.external_sign_in_how), sheets.onSignIn, wide)
            sheet -> MainButton(stringResource(R.string.agents_sign_in), sheets.onSignIn, wide)
            else -> {
                phase.methods.filter { !it.terminal }.forEach { m -> MainButton(m.name, { actions.onAuthenticate(m.id) }, wide, tonal = true) }
                phase.terminal?.let { t -> MainButton(stringResource(R.string.external_open_terminal), { actions.onOpenTerminal(t) }, wide) }
            }
        }
    }
    ActionRow(contentPadding = PaddingValues()) {
        if (phase.why == ExternalPhase.SignIn.Why.NO_CREDENTIAL) {
            // Locus only looked for the usual sign-in file: the user may be signed in another way.
            TextButton(onClick = actions.onTryAnyway) { Text(stringResource(R.string.external_try_anyway)) }
        } else {
            TextButton(onClick = actions.onReconnect) { Text(stringResource(R.string.external_signed_in)) }
        }
        if (phase.stderr.isNotBlank()) TextButton(onClick = sheets.onOutput) { Text(stringResource(R.string.external_show_output)) }
    }
}
