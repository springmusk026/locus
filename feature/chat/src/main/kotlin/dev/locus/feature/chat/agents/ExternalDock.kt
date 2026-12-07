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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.locus.core.data.acp.AcpAuthMethod
import dev.locus.core.data.acp.AcpModes
import dev.locus.core.data.acp.AcpPlanEntry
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
    val busy = state.working || state.connecting || state.queued != null
    val enabled = phase !is ExternalPhase.SignIn && !(phase is ExternalPhase.Offline && phase.problem is ExternalProblem.Version)
    val canSend = enabled && !busy && text.isNotBlank()
    // Not "running" for the box: its placeholder would say Locus takes messages mid-task, which an external agent doesn't.
    val flags = ComposerFlags(enabled, running = false, answering = false, aside = false, asking = false, canSend = canSend, canListen = false, imeSend = false)
    val focus = remember { FocusRequester() }
    var field by remember { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
    Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.sm).floatingSurface()) {
        val plan = state.transcript.plan
        if (!plan.isNullOrEmpty()) {
            ChecklistStrip(plan.map(AcpPlanEntry::toTodo), running = state.working)
            GroupDivider(inset = Spacing.lg)
        }
        ComposerFieldRow(
            text, onTextChange, flags,
            ComposerPlaceholder(stringResource(R.string.external_composer_placeholder, agentName), planMode = false),
            onSend, focus, panels = emptyList(), field = field,
        ) { field = it }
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
internal fun PhaseBanner(header: ExternalChatHeader, state: ExternalChatState, actions: ExternalChatActions) {
    when (val phase = state.phase) {
        is ExternalPhase.Connecting -> ConnectingLine(header, phase.step, actions.onStop)
        is ExternalPhase.SignIn -> SignInBanner(header, phase.methods, phase.terminal, actions)
        is ExternalPhase.Offline -> phase.problem?.let { ProblemBanner(header, it, actions) }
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
            },
            Tone.Live,
            Modifier.weight(1f),
        )
        TextButton(onClick = onCancel) { Text(stringResource(R.string.external_cancel)) }
    }
}

@Composable
private fun SignInBanner(header: ExternalChatHeader, methods: List<AcpAuthMethod>, terminal: String?, actions: ExternalChatActions, modifier: Modifier = Modifier) {
    val name = header.spec.name
    val ssh = header.where as? ExternalWhere.Ssh
    Column(modifier) {
        Banner(
            text = when {
                ssh != null -> stringResource(R.string.external_sign_in_machine, name, ssh.hostLabel)
                terminal != null -> stringResource(R.string.external_sign_in_terminal_body, name)
                else -> stringResource(R.string.external_sign_in_methods, name)
            },
            tone = Tone.Caution,
            modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs),
            title = stringResource(R.string.external_sign_in_title, name),
            actionsBelow = true,
        ) {
            ActionRow(contentPadding = PaddingValues()) {
                methods.filter { !it.terminal }.forEach { m -> OutlinedButton(onClick = { actions.onAuthenticate(m.id) }) { Text(m.name) } }
                if (terminal != null) Button(onClick = { actions.onOpenTerminal(terminal) }) { Text(stringResource(R.string.external_open_terminal)) }
                TextButton(onClick = actions.onReconnect) { Text(stringResource(R.string.external_signed_in)) }
            }
        }
        if (ssh != null) header.spec.desktopSignIn?.let { CommandBlock(it, Modifier.padding(horizontal = Spacing.lg)) }
    }
}

@Composable
private fun ProblemBanner(header: ExternalChatHeader, problem: ExternalProblem, actions: ExternalChatActions, modifier: Modifier = Modifier) {
    val onPhone = header.where is ExternalWhere.Phone
    val (title, body) = problemText(header, problem)
    val stderr = problemStderr(problem)
    val tone = if (problem is ExternalProblem.BadSystemCall || problem is ExternalProblem.Version) Tone.Caution else Tone.Critical
    Column(modifier) {
        Banner(body, tone, Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs), title = title, actionsBelow = true) {
            ProblemActions(header, problem, actions)
        }
        if (problem is ExternalProblem.NotInstalled && !onPhone && header.spec.desktopInstall.isNotBlank()) {
            CommandBlock(header.spec.desktopInstall, Modifier.padding(horizontal = Spacing.lg))
        }
        if (stderr.isNotBlank()) {
            CommandBlock(stderr.trim().lines().takeLast(STDERR_LINES).joinToString("\n"), Modifier.padding(horizontal = Spacing.lg))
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
        is ExternalProblem.Timeout -> stringResource(R.string.external_problem_timeout_title, name) to stringResource(R.string.external_problem_timeout_body, name)
        is ExternalProblem.SshFailed -> stringResource(R.string.external_problem_ssh_title, machine) to problem.message
        ExternalProblem.SshDropped -> stringResource(R.string.external_problem_dropped_title, machine) to stringResource(R.string.external_problem_dropped_body, name)
        is ExternalProblem.Version -> stringResource(R.string.external_problem_version_title) to stringResource(R.string.external_problem_version_body, name, problem.version)
        is ExternalProblem.Failed -> stringResource(R.string.external_problem_failed_title, name) to problem.message
    }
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
private fun ProblemActions(header: ExternalChatHeader, problem: ExternalProblem, actions: ExternalChatActions) {
    val installable = problem is ExternalProblem.NotInstalled && header.where is ExternalWhere.Phone && header.spec.runsOnPhone && !header.spec.custom
    ActionRow(contentPadding = PaddingValues()) {
        if (problem is ExternalProblem.LinuxMissing) Button(onClick = actions.onOpenLinux) { Text(stringResource(R.string.agents_set_up_linux)) }
        if (installable) Button(onClick = actions.onInstall) { Text(stringResource(R.string.agents_install)) }
        if (problem !is ExternalProblem.Version && problem !is ExternalProblem.LinuxMissing) {
            TextButton(onClick = actions.onReconnect) { Text(stringResource(R.string.external_reconnect)) }
        }
    }
}

/** Lines of the agent's error output shown under a problem: the end, where the error is. */
private const val STDERR_LINES = 6
