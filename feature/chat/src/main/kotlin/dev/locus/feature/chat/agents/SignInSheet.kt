package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.data.acp.AgentSignIn
import dev.locus.core.data.acp.AgentSignIns
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.LoginPrompt
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusLine
import dev.locus.core.designsystem.WorkingStatusLine
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.feature.chat.R
import kotlinx.coroutines.delay

/**
 * Signing an agent in on the phone without the terminal (docs/design/external-agents.md, "Signing in").
 * The vendor's own login runs hidden; this shows what it asks for: a link and a code to type there
 * (device code), a link that comes back by itself (browser), or a link and a box for the code the page
 * shows (paste-back). On a [machine] (its name) the login runs there instead, over SSH. Starting, waiting, checking, signed in, failed and cancelled each say so.
 */
@Composable
internal fun SignInSheet(spec: ExternalAgentSpec, signIn: AgentSignIn?, actions: SignInActions, machine: String? = null) {
    val phase = signIn?.phase ?: AgentSignIn.Phase.Starting
    val running = signIn?.running != false
    // Start once when the sheet opens; a finished one waits for Try again.
    LaunchedEffect(spec.id) { if (signIn == null || signIn.agentId != spec.id) actions.onStart() }
    if (phase == AgentSignIn.Phase.SignedIn) {
        LaunchedEffect(Unit) {
            delay(SIGNED_IN_PAUSE_MS)
            actions.onSignedIn()
        }
    }
    LocusSheet(
        title = signInTitle(spec, machine, done = phase == AgentSignIn.Phase.SignedIn),
        // Back or a swipe while the login runs is Cancel: it stops the command and closes, never just hides.
        onDismiss = {
            if (running) actions.onCancel()
            actions.onDismiss()
        },
    ) {
        SignInBody(spec, phase, signIn, actions, machine)
        if (phase != AgentSignIn.Phase.SignedIn) SignInFooter(spec, running, actions, terminal = machine == null)
    }
}

@Composable
private fun signInTitle(spec: ExternalAgentSpec, machine: String?, done: Boolean): String = when {
    done -> stringResource(R.string.signin_done_title, spec.name)
    machine != null -> stringResource(R.string.signin_machine_title, spec.name, machine)
    else -> stringResource(R.string.signin_title, spec.name)
}

/**
 * The quiet way out, at the bottom: the terminal link, then Cancel while the command runs or Close after.
 * Text buttons, not the header's filled action: leaving isn't the sheet's main step. None once signed in
 * (the sheet goes on by itself).
 */
@Composable
private fun SignInFooter(spec: ExternalAgentSpec, running: Boolean, actions: SignInActions, terminal: Boolean) {
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = if (terminal) Arrangement.SpaceBetween else Arrangement.End,
        verticalArrangement = Arrangement.Center,
    ) {
        // Locus's terminal is the phone's: it can't sign in on a machine.
        if (terminal) TerminalLink(spec, actions)
        TextButton(
            onClick = if (running) actions.onCancel else actions.onDismiss,
            modifier = Modifier.heightIn(min = Sizes.touchTarget),
        ) { Text(stringResource(if (running) R.string.signin_cancel else R.string.signin_close), style = LocusType.label) }
    }
}

@Composable
private fun SignInBody(spec: ExternalAgentSpec, phase: AgentSignIn.Phase, signIn: AgentSignIn?, actions: SignInActions, machine: String?) {
    Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        when (phase) {
            AgentSignIn.Phase.Starting -> WorkingStatusLine(stringResource(R.string.signin_starting, spec.name))
            AgentSignIn.Phase.Waiting -> Waiting(spec, signIn ?: AgentSignIn(spec.id), actions, machine)
            AgentSignIn.Phase.Verifying -> WorkingStatusLine(stringResource(R.string.signin_verifying))
            AgentSignIn.Phase.SignedIn -> StatusLine(stringResource(R.string.signin_done_body), Tone.Live)
            is AgentSignIn.Phase.Failed -> {
                Failed(spec, phase, signIn?.output.orEmpty(), actions)
                MayStillRun(signIn, machine)
            }
            AgentSignIn.Phase.Cancelled -> {
                SupportingText(stringResource(R.string.signin_cancelled), style = LocusType.rowSupporting)
                MayStillRun(signIn, machine)
                Button(onClick = actions.onStart) { Text(stringResource(R.string.signin_retry)) }
            }
        }
    }
}

/** The caution of [MachineInstallSheet], for a sign-in [machine] didn't confirm the end of. */
@Composable
private fun MayStillRun(signIn: AgentSignIn?, machine: String?) {
    if (signIn?.mayStillRun == true && machine != null) Banner(stringResource(R.string.agents_machine_may_run, machine), Tone.Caution)
}

/** The command asked for something: a yes or no, or a page to open with a code to type there or to paste back. */
@Composable
private fun Waiting(spec: ExternalAgentSpec, signIn: AgentSignIn, actions: SignInActions, machine: String?) {
    val prompt = signIn.prompt
    prompt.question?.let { question ->
        SupportingText(stringResource(R.string.signin_question, spec.name), style = LocusType.rowSupporting)
        Output(question)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.sm, Alignment.End)) {
            OutlinedButton(onClick = { actions.onAnswer(false) }, modifier = Modifier.heightIn(min = Sizes.touchTarget)) { Text(stringResource(R.string.signin_no)) }
            Button(onClick = { actions.onAnswer(true) }, modifier = Modifier.heightIn(min = Sizes.touchTarget)) { Text(stringResource(R.string.signin_yes)) }
        }
        return
    }
    val url = prompt.url ?: return
    // A login known to end with a code to paste gets the box from the start: the prompt may come only after the page.
    val flow = if (prompt.flow == LoginPrompt.Flow.BROWSER && spec.login?.pasteBack == true) LoginPrompt.Flow.PASTE_CODE else prompt.flow
    when (flow) {
        LoginPrompt.Flow.DEVICE_CODE -> DeviceCode(url, prompt.code.orEmpty())
        LoginPrompt.Flow.PASTE_CODE -> PasteBack(url, signIn, actions)
        else -> if (machine != null) SignInThere(spec, machine) else {
            SupportingText(stringResource(R.string.signin_browser_body), style = LocusType.rowSupporting)
            OpenPage(url, primary = true)
            WorkingStatusLine(stringResource(R.string.signin_waiting_browser))
        }
    }
}

@Composable
private fun Failed(spec: ExternalAgentSpec, failed: AgentSignIn.Phase.Failed, output: String, actions: SignInActions) {
    val body = when {
        failed.message == AgentSignIns.TIMED_OUT -> stringResource(R.string.signin_timed_out)
        // One plain line; what it printed is in full in the box below.
        failed.crash != null -> stringResource(R.string.signin_failed_crash, spec.name, failed.crash.orEmpty())
        failed.message.isNotBlank() -> failed.message
        failed.code != null -> stringResource(R.string.signin_failed_code, spec.name, failed.code ?: 0)
        else -> stringResource(R.string.signin_failed_body, spec.name)
    }
    Banner(body, Tone.Critical, title = stringResource(R.string.signin_failed_title), actionsBelow = true) {
        Button(onClick = actions.onStart) { Text(stringResource(R.string.signin_retry)) }
    }
    val lines = output.lines().filter { it.isNotBlank() }.takeLast(OUTPUT_LINES)
    if (lines.isNotEmpty() && failed.message != AgentSignIns.TIMED_OUT) {
        SectionLabel(stringResource(R.string.signin_output))
        Output(lines.joinToString("\n"))
    }
}

/** What the command printed, in the code font, wrapped (a long error line stays readable), selectable. */
@Composable
private fun Output(text: String) {
    SelectionContainer {
        CodeSurface(Modifier.fillMaxWidth()) {
            Text(text, Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm), style = LocusType.code)
        }
    }
}

/** The way out, small: the same sign-in in Locus's terminal. */
@Composable
private fun TerminalLink(spec: ExternalAgentSpec, actions: SignInActions) {
    val command = spec.signIn ?: return
    TextButton(
        onClick = { actions.onCancel(); actions.onTerminal(command) },
        modifier = Modifier.heightIn(min = Sizes.touchTarget),
    ) {
        Icon(LocusIcons.Terminal, contentDescription = null, Modifier.padding(end = Spacing.sm))
        Text(stringResource(R.string.signin_terminal), style = LocusType.label)
    }
}

/** How long "Signed in" shows before what was waiting goes on. */
private const val SIGNED_IN_PAUSE_MS = 900L

private const val OUTPUT_LINES = 8
