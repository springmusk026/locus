package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.data.acp.AgentOutput
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalProblem
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusLine
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.WrappingStatusLine
import dev.locus.core.designsystem.Locus
import dev.locus.core.model.SettingsDestination
import dev.locus.feature.chat.R

/** What stands between the user and the agent right now: starting, signing in, or why it isn't running. */
@Composable
internal fun PhaseBanner(header: ExternalChatHeader, state: ExternalChatState, actions: ExternalChatActions, sheets: DockSheets = DockSheets()) {
    when (val phase = state.phase) {
        is ExternalPhase.Connecting -> ConnectingLine(header, phase.step, actions.onStop)
        is ExternalPhase.SignIn -> SignInBanner(header, phase, state.queued != null, actions, sheets)
        is ExternalPhase.Offline -> phase.problem?.let { ProblemBanner(header, it, actions, sheets) }
        ExternalPhase.Ready -> {
            state.failed?.let { FailureBanner(header, it, actions) }
            state.cutOff?.let { CutOffBanner(header, actions) }
            // One at a time: what just went wrong first, then what keeps commands from running, then a version that stops working.
            val quiet = state.failed == null && state.cutOff == null
            state.modeTrouble?.takeIf { quiet }?.let { ModeTroubleBanner(header, it, actions) }
            state.agent?.version?.takeIf { quiet && state.modeTrouble == null }?.let { ChatOldVersion(header, it, actions) }
        }
        is ExternalPhase.Working -> if (state.away) AwayLine(header, phase.stopping, actions.onReconnect)
    }
}

/**
 * The connection is down while the agent goes on working on its machine ([ExternalChatState.away]): Locus attaches again
 * by itself, Try now does it at once. Announced politely, once. Stop stays where it is in every turn.
 */
@Composable
private fun AwayLine(header: ExternalChatHeader, stopping: Boolean, onTryNow: () -> Unit) {
    val machine = (header.where as? ExternalWhere.Ssh)?.hostLabel ?: header.spec.name
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.xs).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        WrappingStatusLine(
            if (stopping) stringResource(R.string.external_away_stopping, machine, header.spec.name) else stringResource(R.string.external_away, machine, header.spec.name),
            Tone.Live, Modifier.weight(1f), maxLines = AWAY_LINES,
        )
        TextButton(onClick = onTryNow) { Text(stringResource(R.string.external_away_try_now)) }
    }
}

private const val AWAY_LINES = 4

@Composable
private fun ConnectingLine(header: ExternalChatHeader, step: ExternalPhase.Connecting.Step, onCancel: () -> Unit) {
    // Quiet: the agent starts by itself when the chat opens, and the box takes a message meanwhile. Only a sign-in the
    // agent runs itself (it can take minutes, waiting for a browser) and a reconnect can be cancelled here; a waiting
    // message has Stop. Reconnecting is announced politely, once: its attempts don't change the line.
    val name = header.spec.name
    val machine = (header.where as? ExternalWhere.Ssh)?.hostLabel
    val announced = if (step == ExternalPhase.Connecting.Step.RECONNECTING) Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite } else Modifier
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.xs).then(announced),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusLine(
            when (step) {
                ExternalPhase.Connecting.Step.STARTING -> machine?.let { stringResource(R.string.external_connecting_machine, name, it) } ?: stringResource(R.string.external_connecting_start, name)
                ExternalPhase.Connecting.Step.HANDSHAKE -> stringResource(R.string.external_connecting_handshake, name)
                ExternalPhase.Connecting.Step.SESSION -> stringResource(R.string.external_connecting_session)
                ExternalPhase.Connecting.Step.HISTORY -> stringResource(R.string.external_connecting_history)
                ExternalPhase.Connecting.Step.SIGN_IN -> stringResource(R.string.external_connecting_sign_in, name)
                ExternalPhase.Connecting.Step.RECONNECTING -> stringResource(R.string.external_connecting_reconnecting, machine ?: name)
            },
            Tone.Live,
            Modifier.weight(1f),
        )
        if (step == ExternalPhase.Connecting.Step.SIGN_IN || step == ExternalPhase.Connecting.Step.RECONNECTING) TextButton(onClick = onCancel) { Text(stringResource(R.string.external_cancel)) }
    }
}

@Composable
private fun ProblemBanner(header: ExternalChatHeader, problem: ExternalProblem, actions: ExternalChatActions, sheets: DockSheets, modifier: Modifier = Modifier) {
    val onPhone = header.where is ExternalWhere.Phone
    val (title, body) = problemText(header, problem)
    val stderr = problemStderr(problem)
    val tone = if (problem is ExternalProblem.BadSystemCall || problem is ExternalProblem.Version || problem is ExternalProblem.SshAway) Tone.Caution else Tone.Critical
    Column(modifier) {
        Banner(body, tone, Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs), title = title, actionsBelow = true) {
            ProblemActions(header, problem, actions, sheets)
        }
        val install = header.spec.desktopInstall.takeIf { !onPhone && !header.machineGone && it.isNotBlank() }
        if (problem is ExternalProblem.NotInstalled && install != null) {
            CommandBlock(install, Modifier.padding(horizontal = Spacing.lg), wrap = true)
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
    if (header.machineGone) return stringResource(R.string.external_problem_removed_title) to stringResource(R.string.external_problem_removed_body, name)
    return when (problem) {
        is ExternalProblem.LinuxMissing -> stringResource(R.string.external_problem_linux_title) to (problem.reason ?: stringResource(R.string.agents_linux_missing_body))
        is ExternalProblem.NotInstalled -> stringResource(R.string.external_problem_missing_title, name) to
            missingBody(header, name, machine)
        is ExternalProblem.BadSystemCall -> stringResource(R.string.external_problem_syscall_title, name) to stringResource(R.string.external_problem_syscall_body, name)
        is ExternalProblem.Exited -> stringResource(R.string.external_problem_exited_title, name) to stringResource(R.string.external_problem_exited_body, problem.code)
        is ExternalProblem.Timeout -> stringResource(R.string.external_problem_timeout_title, name) to timeoutBody(name, problem.method)
        is ExternalProblem.SshFailed -> stringResource(R.string.external_problem_ssh_title, machine) to problem.message
        ExternalProblem.SshDropped -> stringResource(R.string.external_problem_dropped_title, machine) to stringResource(R.string.external_problem_dropped_body)
        is ExternalProblem.SshAway -> stringResource(R.string.external_problem_ssh_title, machine) to (problem.refused ?: stringResource(R.string.external_problem_away_body, name))
        is ExternalProblem.Version -> stringResource(R.string.external_problem_version_title) to stringResource(R.string.external_problem_version_body, name, problem.version)
        is ExternalProblem.Failed -> stringResource(R.string.external_problem_failed_title, name) to problem.message
    }
}

/** Why the agent's program isn't there: not installed yet on the phone (or withdrawn, so it can't be), or on the computer. */
@Composable
private fun missingBody(header: ExternalChatHeader, name: String, machine: String): String = when {
    header.where !is ExternalWhere.Phone -> stringResource(R.string.external_problem_missing_machine, name, machine)
    header.spec.phoneWithdrawn -> stringResource(R.string.external_problem_withdrawn_phone, name)
    else -> stringResource(R.string.external_problem_missing_phone, name)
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

/** Whether Locus can install the agent where the chat runs: with its steps on the phone, or its documented command on a machine that isn't closed to commands. */
internal fun installableHere(header: ExternalChatHeader): Boolean = when (header.where) {
    is ExternalWhere.Phone -> header.spec.runsOnPhone && !header.spec.phoneWithdrawn && !header.spec.custom
    is ExternalWhere.Ssh -> header.machineCommands && header.spec.desktopInstall.isNotBlank()
}

/** Set up Linux, Install (an agent missing where it runs, when Locus can install it there), and Reconnect where trying again can help. */
@Composable
private fun ProblemActions(header: ExternalChatHeader, problem: ExternalProblem, actions: ExternalChatActions, sheets: DockSheets) {
    // Its computer was removed, or Android stops the agent on this phone each time: nothing here can bring it back.
    if (header.machineGone || problem is ExternalProblem.BadSystemCall) return
    val installable = problem is ExternalProblem.NotInstalled && installableHere(header)
    val settings = Locus.settings
    ActionRow(contentPadding = PaddingValues()) {
        if (problem is ExternalProblem.LinuxMissing) Button(onClick = actions.onOpenLinux) { Text(stringResource(R.string.agents_set_up_linux)) }
        if (installable) Button(onClick = actions.onInstall) { Text(header.machine?.let { stringResource(R.string.agents_machine_install, it) } ?: stringResource(R.string.agents_install)) }
        // Refused: the host key or the login is to be put right in the machine's settings.
        if (problem is ExternalProblem.SshFailed && problem.refused) Button(onClick = { settings?.open(SettingsDestination.Ssh) }) { Text(stringResource(R.string.agents_machine_open_ssh)) }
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
