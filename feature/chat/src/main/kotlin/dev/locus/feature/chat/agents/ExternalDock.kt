package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AcpModes
import dev.locus.core.data.acp.AcpPlanEntry
import dev.locus.core.data.acp.AgentOutput
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalProblem
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusLine
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.floatingSurface
import dev.locus.core.model.TodoItem
import dev.locus.core.model.TodoStatus
import dev.locus.feature.chat.BarPill
import dev.locus.feature.chat.ChecklistStrip
import dev.locus.feature.chat.ComposerFieldRow
import dev.locus.feature.chat.ComposerFlags
import dev.locus.feature.chat.ComposerPlaceholder
import dev.locus.feature.chat.R
import dev.locus.feature.chat.RoundAction
import dev.locus.feature.chat.rememberComposerTextState

/** The bar: the plan docked on top, the text box, the mode, and Send or Stop. */
@Composable
internal fun ExternalComposer(
    text: String,
    onTextChange: (String) -> Unit,
    state: ExternalChatState,
    agentName: String,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onModes: () -> Unit,
) {
    val phase = state.phase
    // A message waiting for a sign-in isn't running: the banner above says what to do, not Stop.
    val busy = state.working || state.connecting || (state.queued != null && phase !is ExternalPhase.SignIn)
    val enabled = phase !is ExternalPhase.SignIn && !(phase is ExternalPhase.Offline && phase.problem is ExternalProblem.Version)
    val canSend = enabled && !busy && text.isNotBlank()
    // Not "running" for the box: its placeholder would say Locus takes messages mid-task, which an external agent doesn't.
    val flags = ComposerFlags(enabled, running = false, answering = false, aside = false, asking = false, canSend = canSend, canListen = false, imeSend = false)
    val focus = remember { FocusRequester() }
    val box = rememberComposerTextState(text, onTextChange)
    Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.sm).floatingSurface()) {
        val plan = state.transcript.plan
        if (!plan.isNullOrEmpty()) {
            ChecklistStrip(plan.map(AcpPlanEntry::toTodo), running = state.working)
            GroupDivider(inset = Spacing.lg)
        }
        // No pictures in v1 (docs/design/external-agents.md, "Not in v1"): a pasted one isn't attached.
        ComposerFieldRow(
            text, flags,
            ComposerPlaceholder(stringResource(R.string.external_composer_placeholder, agentName), planMode = false),
            onSend, focus, panels = emptyList(), state = box, attach = {},
        )
        Row(Modifier.fillMaxWidth().padding(start = Spacing.xs, end = Spacing.sm, bottom = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            state.modes?.takeIf { it.available.size > 1 }?.let { ModePill(it, enabled = !busy, onModes) }
            Spacer(Modifier.weight(1f))
            if (busy && !canSend) {
                val stopping = (phase as? ExternalPhase.Working)?.stopping == true
                RoundAction(
                    LocusIcons.Stop, stringResource(if (stopping) R.string.external_stopping else R.string.external_stop),
                    MaterialTheme.colorScheme.onSurface, MaterialTheme.colorScheme.surface, enabled = !stopping, onClick = onStop,
                )
            } else {
                SendAction(canSend, onSend)
            }
        }
    }
}

/** The agent's current mode; tap to pick another. */
@Composable
private fun ModePill(modes: AcpModes, enabled: Boolean, onModes: () -> Unit) {
    val name = modes.available.firstOrNull { it.id == modes.current }?.name ?: modes.current
    BarPill(
        label = name,
        active = false,
        enabled = enabled,
        description = stringResource(R.string.external_mode_description, name),
        onClickLabel = stringResource(R.string.external_mode_change),
        onClick = onModes,
        icon = LocusIcons.Layers,
    )
}

@Composable
private fun SendAction(canSend: Boolean, onSend: () -> Unit) {
    RoundAction(
        LocusIcons.Send,
        stringResource(R.string.external_send),
        if (canSend) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.subtleFill),
        if (canSend) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.disabled),
        enabled = canSend,
        onClick = onSend,
    )
}

private fun AcpPlanEntry.toTodo() = TodoItem(content, TodoStatus.parse(status) ?: TodoStatus.PENDING)

/** What stands between the user and the agent right now: starting, signing in, or why it isn't running. */
@Composable
internal fun PhaseBanner(header: ExternalChatHeader, state: ExternalChatState, actions: ExternalChatActions, sheets: DockSheets = DockSheets()) {
    when (val phase = state.phase) {
        is ExternalPhase.Connecting -> ConnectingLine(header, phase.step, actions.onStop)
        is ExternalPhase.SignIn -> SignInBanner(header, phase, state.queued != null, actions, sheets)
        is ExternalPhase.Offline -> phase.problem?.let { ProblemBanner(header, it, actions, sheets) }
        ExternalPhase.Ready -> state.failed?.let { FailureBanner(header, it, actions) }
        else -> Unit
    }
}

@Composable
private fun ConnectingLine(header: ExternalChatHeader, step: ExternalPhase.Connecting.Step, onCancel: () -> Unit) {
    val name = header.spec.name
    val machine = (header.where as? ExternalWhere.Ssh)?.hostLabel
    Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
        StatusLine(
            when (step) {
                ExternalPhase.Connecting.Step.STARTING -> machine?.let { stringResource(R.string.external_connecting_machine, name, it) } ?: stringResource(R.string.external_connecting_start, name)
                ExternalPhase.Connecting.Step.HANDSHAKE -> stringResource(R.string.external_connecting_handshake, name)
                ExternalPhase.Connecting.Step.SESSION -> stringResource(R.string.external_connecting_session)
                ExternalPhase.Connecting.Step.SIGN_IN -> stringResource(R.string.external_connecting_sign_in, name)
            },
            Tone.Live,
            Modifier.weight(1f),
        )
        TextButton(onClick = onCancel) { Text(stringResource(R.string.external_cancel)) }
    }
}

@Composable
private fun ProblemBanner(header: ExternalChatHeader, problem: ExternalProblem, actions: ExternalChatActions, sheets: DockSheets, modifier: Modifier = Modifier) {
    val onPhone = header.where is ExternalWhere.Phone
    val (title, body) = problemText(header, problem)
    val stderr = problemStderr(problem)
    val tone = if (problem is ExternalProblem.BadSystemCall || problem is ExternalProblem.Version) Tone.Caution else Tone.Critical
    Column(modifier) {
        Banner(body, tone, Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs), title = title, actionsBelow = true) {
            ProblemActions(header, problem, actions, sheets)
        }
        if (problem is ExternalProblem.NotInstalled && !onPhone && header.spec.desktopInstall.isNotBlank()) {
            CommandBlock(header.spec.desktopInstall, Modifier.padding(horizontal = Spacing.lg))
        }
        // A timeout's output is in its own sheet (Show agent output): it's the log of a program that hung, often long.
        // Its last meaningful lines, wrapped: a long one is read whole, not cut at the screen's edge.
        val lastWords = AgentOutput.lastWords(stderr)
        if (lastWords.isNotBlank() && problem !is ExternalProblem.Timeout) {
            CommandBlock(lastWords, Modifier.padding(horizontal = Spacing.lg), wrap = true)
        }
    }
}

/** The problem's title and body. */
@Composable
private fun problemText(header: ExternalChatHeader, problem: ExternalProblem): Pair<String, String> {
    val name = header.spec.name
    val machine = (header.where as? ExternalWhere.Ssh)?.hostLabel.orEmpty()
    return when (problem) {
        is ExternalProblem.LinuxMissing -> stringResource(R.string.external_problem_linux_title) to (problem.reason ?: stringResource(R.string.agents_linux_missing_body))
        is ExternalProblem.NotInstalled -> stringResource(R.string.external_problem_missing_title, name) to
            if (header.where is ExternalWhere.Phone) stringResource(R.string.external_problem_missing_phone, name) else stringResource(R.string.external_problem_missing_machine, name, machine)
        is ExternalProblem.BadSystemCall -> stringResource(R.string.external_problem_syscall_title, name) to stringResource(R.string.external_problem_syscall_body, name)
        is ExternalProblem.Exited -> stringResource(R.string.external_problem_exited_title, name) to stringResource(R.string.external_problem_exited_body, problem.code)
        is ExternalProblem.Timeout -> stringResource(R.string.external_problem_timeout_title, name) to timeoutBody(name, problem.method)
        is ExternalProblem.SshFailed -> stringResource(R.string.external_problem_ssh_title, machine) to problem.message
        ExternalProblem.SshDropped -> stringResource(R.string.external_problem_dropped_title, machine) to stringResource(R.string.external_problem_dropped_body, name)
        is ExternalProblem.Version -> stringResource(R.string.external_problem_version_title) to stringResource(R.string.external_problem_version_body, name, problem.version)
        is ExternalProblem.Failed -> stringResource(R.string.external_problem_failed_title, name) to problem.message
    }
}

/** What hung: the agent's start (initialize), opening the session, or another request. */
@Composable
private fun timeoutBody(name: String, method: String?): String = when (method) {
    "initialize" -> stringResource(R.string.external_problem_timeout_start, name)
    "session/new", "session/load" -> stringResource(R.string.external_problem_timeout_session, name)
    else -> stringResource(R.string.external_problem_timeout_body, name)
}

/** What the agent wrote to stderr before the problem, when it's known. */
private fun problemStderr(problem: ExternalProblem): String = when (problem) {
    is ExternalProblem.Exited -> problem.stderr
    is ExternalProblem.BadSystemCall -> problem.stderr
    is ExternalProblem.Timeout -> problem.stderr
    is ExternalProblem.Failed -> problem.stderr
    else -> ""
}

/** Set up Linux, Install (an agent missing from the phone), and Reconnect where trying again can help. */
@Composable
private fun ProblemActions(header: ExternalChatHeader, problem: ExternalProblem, actions: ExternalChatActions, sheets: DockSheets) {
    val installable = problem is ExternalProblem.NotInstalled && header.where is ExternalWhere.Phone && header.spec.runsOnPhone && !header.spec.custom
    ActionRow(contentPadding = PaddingValues()) {
        if (problem is ExternalProblem.LinuxMissing) Button(onClick = actions.onOpenLinux) { Text(stringResource(R.string.agents_set_up_linux)) }
        if (installable) Button(onClick = actions.onInstall) { Text(stringResource(R.string.agents_install)) }
        if (problem is ExternalProblem.Timeout) {
            // Retry first: a slow start can pass the second time. The output says what the agent was doing.
            Button(onClick = actions.onReconnect) { Text(stringResource(R.string.external_retry)) }
            if (problemStderr(problem).isNotBlank()) TextButton(onClick = sheets.onOutput) { Text(stringResource(R.string.external_show_output)) }
        } else if (problem !is ExternalProblem.Version && problem !is ExternalProblem.LinuxMissing) {
            TextButton(onClick = actions.onReconnect) { Text(stringResource(R.string.external_reconnect)) }
        }
    }
}

/** Lines of the agent's error output shown under a problem: the end, where the error is. */
