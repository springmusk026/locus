package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.MachineAgent
import dev.locus.core.data.acp.MachineAgentState
import dev.locus.core.data.acp.MachineAgentState.Status
import dev.locus.core.designsystem.AddRow
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.isLargeFont
import dev.locus.core.designsystem.WorkingStatusLine
import dev.locus.core.model.SettingsDestination
import dev.locus.feature.chat.R

/** The chip's words and tone for an agent on a machine, as Locus last saw it. */
@Composable
internal fun machineLabel(state: MachineAgentState?): Pair<String, Tone> {
    if (state?.checking == true) return stringResource(R.string.agents_status_checking) to Tone.Neutral
    return when (state?.status) {
        null -> stringResource(R.string.agents_machine_not_checked) to Tone.Neutral
        Status.READY -> stringResource(R.string.agents_status_ready) to Tone.Live
        Status.READY_NO_SIGN_IN -> stringResource(R.string.agents_status_ready_free) to Tone.Live
        Status.INSTALLED -> stringResource(R.string.agents_status_installed) to Tone.Brand
        Status.NEEDS_SIGN_IN -> stringResource(R.string.agents_status_needs_sign_in) to Tone.Caution
        Status.NOT_INSTALLED -> stringResource(R.string.agents_status_not_installed) to Tone.Neutral
        Status.UNKNOWN -> stringResource(R.string.agents_machine_unknown) to Tone.Neutral
        Status.UNREACHABLE -> stringResource(R.string.agents_machine_unreachable) to Tone.Critical
        Status.REFUSED -> stringResource(R.string.agents_machine_refused) to Tone.Critical
    }
}

/** [machineLabel] for a chip at a row's end, as [statusChip] is for the phone's. */
@Composable
internal fun machineChip(state: MachineAgentState?): Pair<String, Tone> =
    machineLabel(if (state?.status == Status.READY_NO_SIGN_IN) state.copy(status = Status.READY) else state)

/** The agent is ready there on its free models, and no check is running that may say otherwise. */
internal val MachineAgentState.onFreeModels: Boolean get() = status == Status.READY_NO_SIGN_IN && !checking

/** The agent's sheet, "On your computers": each machine with the agent's last known state, and Add a machine. */
@Composable
internal fun MachinesSection(spec: ExternalAgentSpec, where: AgentWhere, onMachine: (hostId: String) -> Unit) {
    val settings = Locus.settings
    SectionLabel(stringResource(R.string.agents_machines_section))
    if (where.machines.isEmpty()) SupportingText(stringResource(R.string.agents_computer_body, spec.name), style = LocusType.rowSupporting)
    JoinedList {
        where.machines.forEach { m ->
            piece {
                val state = where.states[MachineAgent(spec.id, m.hostId)]
                val (label, tone) = machineChip(state)
                val status: (@Composable () -> Unit)? = if (m.confirmed) ({ LocusChip(label, tone = tone) }) else null
                val note = machineMeta(spec, state).takeIf { m.confirmed }
                // Beside a large name it was cut to "Need…".
                val under = status.takeIf { isLargeFont() }
                ListRow(
                    title = m.alias,
                    subtitle = if (m.confirmed) null else stringResource(R.string.agents_place_unconfirmed),
                    subtitleMaxLines = 4,
                    onClick = { onMachine(m.hostId) },
                    enabled = m.confirmed,
                    leading = { IconTile(LocusIcons.Server) },
                    meta = if (note == null && under == null) null else ({ note?.invoke(); under?.invoke() }),
                    trailing = if (status == null || under != null) null else ({ status() }),
                )
            }
        }
        piece { AddRow(stringResource(R.string.agents_place_add_machine), onClick = { settings?.open(SettingsDestination.Ssh) }) }
    }
    if (!spec.custom) SupportingText(stringResource(R.string.agents_checked_against, spec.source))
}

/** Under a machine's name: ready on free models, or a version that stops working. */
private fun machineMeta(spec: ExternalAgentSpec, state: MachineAgentState?): (@Composable () -> Unit)? {
    val oldest = spec.outgrown(state?.version)
    return when {
        oldest != null -> ({ OldVersionLine(oldest) })
        state?.onFreeModels == true -> ({ FreeModelsLine() })
        else -> null
    }
}

/** What [MachineAgentSheet] can do. */
internal class MachineAgentActions(
    val onCheck: (force: Boolean) -> Unit = {},
    val onInstall: () -> Unit = {},
    val onSignIn: () -> Unit = {},
    val onStart: () -> Unit = {},
)

/**
 * An agent on one machine: how it stands there, looked up when this opens, and what's next: the documented command and
 * Install, Sign in, or Start chat. [denied]: ssh_exec is set to Deny, so Locus runs nothing there itself and shows the commands.
 */
@Composable
internal fun MachineAgentSheet(spec: ExternalAgentSpec, machine: AgentMachine, state: MachineAgentState?, denied: Boolean, actions: MachineAgentActions, onDismiss: () -> Unit) {
    if (!denied) LaunchedEffect(spec.id, machine.hostId) { actions.onCheck(false) }
    val missing = state?.status == Status.NOT_INSTALLED
    LocusSheet(
        title = stringResource(R.string.agents_machine_title, spec.name, machine.alias),
        subtitle = if (denied) null else machineLabel(state).first,
        onDismiss = onDismiss,
        action = stringResource(R.string.agents_start_chat),
        actionEnabled = !missing,
        onAction = actions.onStart,
    ) {
        Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            when {
                denied -> {
                    spec.outgrown(state?.version)?.let { OldVersionBanner(spec, state?.version.orEmpty(), it) }
                    DeniedBody(spec, machine.alias)
                }
                state?.status == null || state.checking -> WorkingStatusLine(stringResource(R.string.agents_machine_checking, spec.name, machine.alias), maxLines = 2)
                else -> MachineBody(spec, machine.alias, state, actions)
            }
        }
        // A failed look has its own Try again.
        val answered = state?.takeIf { !it.checking }?.status
        if (!denied && answered != null && answered !in FAILED) {
            TextButton(onClick = { actions.onCheck(true) }) { Text(stringResource(R.string.agents_machine_check_again)) }
        }
    }
}

private val FAILED = setOf(Status.UNREACHABLE, Status.REFUSED)

@Composable
internal fun MachineBody(spec: ExternalAgentSpec, alias: String, state: MachineAgentState, actions: MachineAgentActions) {
    spec.outgrown(state.version)?.let {
        val command = spec.desktopInstall.takeIf(String::isNotBlank)
        OldVersionBanner(spec, state.version.orEmpty(), it, machine = alias, onUpdate = actions.onInstall.takeIf { command != null })
        if (command != null) CommandBlock(command, wrap = true)
    }
    when (state.status) {
        Status.NOT_INSTALLED -> InstallHere(spec, alias, actions.onInstall)
        Status.NEEDS_SIGN_IN -> SignInHere(spec, alias, actions.onSignIn)
        Status.READY -> Says(stringResource(R.string.agents_machine_ready_body, alias))
        Status.READY_NO_SIGN_IN -> {
            Says(stringResource(R.string.agents_machine_free_body, alias))
            spec.desktopSignIn?.let { CommandToCopy(it) }
        }
        Status.INSTALLED -> {
            Says(stringResource(R.string.agents_machine_installed_body))
            if (spec.login != null) MainButton(stringResource(R.string.agents_sign_in), actions.onSignIn, Modifier.fillMaxWidth(), tonal = true)
        }
        Status.UNREACHABLE, Status.REFUSED -> MachineTrouble(alias, state) { actions.onCheck(true) }
        Status.UNKNOWN, null -> Says(stringResource(R.string.agents_machine_unknown_body))
    }
}

@Composable
internal fun Says(text: String) = SupportingText(text, style = LocusType.rowSupporting)

/** The exact command, and the button that runs it: pressing it is the go-ahead. */
@Composable
private fun InstallHere(spec: ExternalAgentSpec, alias: String, onInstall: () -> Unit) {
    if (spec.desktopInstall.isBlank()) return Says(stringResource(R.string.agents_machine_custom_missing, spec.name, alias))
    Says(stringResource(R.string.agents_machine_missing_body, spec.name, alias))
    CommandBlock(spec.desktopInstall, wrap = true)
    MainButton(stringResource(R.string.agents_machine_install, alias), onInstall, Modifier.fillMaxWidth())
}

/** Sign in with the same sheet as on the phone, or the command to run there for an agent that has none. */
@Composable
private fun SignInHere(spec: ExternalAgentSpec, alias: String, onSignIn: () -> Unit) {
    val command = spec.desktopSignIn
    when {
        spec.login != null -> {
            Says(stringResource(R.string.agents_machine_sign_in_body, alias))
            MainButton(stringResource(R.string.agents_sign_in), onSignIn, Modifier.fillMaxWidth(), tonal = true)
        }
        command != null -> {
            Says(stringResource(R.string.agents_machine_sign_in_command, alias))
            CommandToCopy(command)
        }
        else -> Says(stringResource(R.string.signin_machine_body_own, spec.name, alias))
    }
}

/** Not reached, or refused: the connection's own words, Try again, and the machine's settings for a refusal. */
@Composable
private fun MachineTrouble(alias: String, state: MachineAgentState, onRetry: () -> Unit) {
    val settings = Locus.settings
    val text = state.message.ifBlank { stringResource(R.string.agents_machine_no_answer) }
    Banner(text, Tone.Critical, title = stringResource(R.string.external_problem_ssh_title, alias), actionsBelow = true) {
        if (state.status == Status.REFUSED) TextButton(onClick = { settings?.open(SettingsDestination.Ssh) }) { Text(stringResource(R.string.agents_machine_open_ssh)) }
        TextButton(onClick = onRetry) { Text(stringResource(R.string.agents_try_again)) }
    }
}

/** ssh_exec is set to Deny: Locus checks, installs and signs in nothing there; the commands to run by hand. */
@Composable
internal fun DeniedBody(spec: ExternalAgentSpec, alias: String) {
    val settings = Locus.settings
    Banner(stringResource(R.string.agents_machine_denied_body), Tone.Caution, title = stringResource(R.string.agents_machine_denied_title), actionsBelow = true) {
        TextButton(onClick = { settings?.open(SettingsDestination.Permissions) }) { Text(stringResource(R.string.agents_machine_open_permissions)) }
    }
    if (spec.desktopInstall.isBlank() && spec.desktopSignIn == null) return
    Says(stringResource(R.string.agents_machine_by_hand, alias))
    if (spec.desktopInstall.isNotBlank()) CommandToCopy(spec.desktopInstall)
    spec.desktopSignIn?.let { CommandToCopy(it) }
}
