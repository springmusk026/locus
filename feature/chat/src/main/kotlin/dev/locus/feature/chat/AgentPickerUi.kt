package dev.locus.feature.chat

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.designsystem.AddRow
import dev.locus.core.designsystem.ChipFlow
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.feature.chat.agents.AgentLogo
import dev.locus.feature.chat.agents.AgentMachine
import dev.locus.feature.chat.agents.statusLabel


/**
 * The model sheet's "Coding agents" card: each agent with its logo, its state and where it runs; disabled with the
 * reason where it can't run (no Linux, no linked computer) and in a temporary chat; Install for one not on the phone yet.
 * With nowhere for any agent to run, one row offers setting up.
 */
@Composable
internal fun AgentsCard(
    rows: List<AgentPickRow>,
    data: AgentPickerData,
    temporary: Boolean,
    searching: Boolean,
    onPick: (AgentPickRow) -> Unit,
    onInstall: (AgentPickRow) -> Unit,
    actions: AgentPickActions,
) {
    SectionLabel(stringResource(R.string.agents_title))
    if (temporary) SectionNote(stringResource(R.string.agents_pick_temporary))
    val setUp = data.nowhere && !searching
    LocusCard(Modifier.padding(bottom = Spacing.sm), contentPadding = PaddingValues(0.dp)) {
        if (setUp) AgentsSetUpRows(temporary, actions) else AgentsPickRows(rows, data, temporary, searching, onPick, onInstall, actions)
    }
    val note = agentPickNote(data).takeUnless { temporary || setUp || rows.isEmpty() }
    if (note != null) SectionNote(stringResource(note))
}

/** What a pick does here, said under the card. */
private fun agentPickNote(data: AgentPickerData): Int = when {
    data.home -> R.string.agents_pick_note_home
    data.startsNew -> R.string.agents_pick_note_new
    else -> R.string.agents_pick_note_convert
}

/** Nowhere for an agent to run yet: what they are, and setting one up. */
@Composable
private fun AgentsSetUpRows(temporary: Boolean, actions: AgentPickActions) {
    ListRow(
        title = stringResource(R.string.agents_pick_setup_title),
        subtitle = stringResource(R.string.agents_pick_setup_body),
        subtitleMaxLines = 4,
        titleMaxLines = 2,
        onClick = actions.openAgents,
        enabled = !temporary,
        leading = { dev.locus.core.designsystem.IconTile(LocusIcons.Terminal) },
    )
    if (!temporary) {
        GroupDivider(inset = 0.dp)
        AddRow(stringResource(R.string.agents_pick_manage), icon = LocusIcons.Settings, onClick = actions.openAgents)
    }
}

/** Each agent, then Set up Linux when some wait on it, then the Agents screen. */
@Composable
private fun AgentsPickRows(
    rows: List<AgentPickRow>,
    data: AgentPickerData,
    temporary: Boolean,
    searching: Boolean,
    onPick: (AgentPickRow) -> Unit,
    onInstall: (AgentPickRow) -> Unit,
    actions: AgentPickActions,
) {
    rows.forEachIndexed { i, r ->
        if (i > 0) GroupDivider(inset = Spacing.lg)
        AgentPickListRow(r, data.machine, enabled = !temporary, onPick = { onPick(r) }, onInstall = { onInstall(r) })
    }
    // One link for every agent that waits on Linux: a link inside a disabled row would be dimmed with it.
    if (!temporary && rows.any { it.access == AgentAccess.NEEDS_LINUX }) {
        GroupDivider(inset = 0.dp)
        AddRow(stringResource(R.string.agents_set_up_linux), icon = LocusIcons.Terminal, onClick = actions.openLinux)
    }
    if (!searching) {
        GroupDivider(inset = 0.dp)
        AddRow(stringResource(R.string.agents_pick_manage), icon = LocusIcons.Settings, onClick = actions.openAgents)
    }
}

/** One agent: logo, name, where it runs (or why it can't), its state, and Install or Set up Linux where that's next. */
@Composable
private fun AgentPickListRow(r: AgentPickRow, machine: AgentMachine?, enabled: Boolean, onPick: () -> Unit, onInstall: () -> Unit) {
    val (label, tone) = agentChip(r)
    val inUse = stringResource(R.string.chat_modelsheet_in_use)
    ListRow(
        title = r.row.spec.name,
        subtitle = agentWhere(r.access, machine),
        subtitleMaxLines = 3,
        titleMaxLines = 2,
        onClick = onPick,
        enabled = enabled && r.access.usable,
        modifier = Modifier.semantics { selected = r.chosen },
        leading = { AgentLogo(r.row.spec, size = IconSize.tileSmall) },
        meta = {
            ChipFlow {
                if (r.chosen) LocusChip(inUse, tone = Tone.Brand)
                // One that can't run here says why in its subtitle; a chip would say it again.
                if (r.access.usable) LocusChip(label, tone = tone, dot = r.row.status == AgentPhoneStatus.RUNNING)
                // In the chips rather than at the end, so a long name keeps the row's width (as the on-device library's Get).
                if (enabled && r.installable) LocusChip(stringResource(R.string.agents_install), tone = Tone.Brand, icon = LocusIcons.Import, onClick = onInstall)
            }
        },
    )
}

/** The row's state: the phone's ("Ready", "Needs sign-in"…), or "Runs over SSH" when only the computer can. */
@Composable
private fun agentChip(r: AgentPickRow): Pair<String, Tone> = when (r.access) {
    AgentAccess.MACHINE -> stringResource(R.string.agents_pick_over_ssh) to Tone.Info
    else -> statusLabel(r.row.status)
}

/** Where the agent would run for this chat, or why it can't. */
@Composable
private fun agentWhere(access: AgentAccess, machine: AgentMachine?): String = when (access) {
    AgentAccess.PHONE -> stringResource(R.string.agents_where_this_phone)
    AgentAccess.BOTH -> stringResource(R.string.agents_pick_phone_or, machine?.alias.orEmpty())
    AgentAccess.MACHINE -> stringResource(R.string.agents_where_on_machine, machine?.alias.orEmpty())
    AgentAccess.NEEDS_LINUX -> stringResource(R.string.agents_pick_needs_linux)
    AgentAccess.NEEDS_COMPUTER -> stringResource(R.string.agents_pick_needs_computer)
}

/**
 * The steps after an agent is picked (from the sheet or a `/` command), one sheet at a time: the first-time
 * explanation, the install started from the row (then the pick goes on), and where it runs when it could be either.
 * [flow] is "explain:<id>", "where:<id>" or "install:<id>"; [onFlow] moves it on, null when done.
 */
@Composable
internal fun AgentPickFlow(flow: String?, data: AgentPickerData, actions: AgentPickActions, onFlow: (String?) -> Unit) {
    // The steps' end from an effect (the agent removed meanwhile, the install sheet dismissed).
    val end by androidx.compose.runtime.rememberUpdatedState(onFlow)
    val stage = flow?.substringBefore(':') ?: return
    val row = data.agents.firstOrNull { it.spec.id == flow.substringAfter(':') }
    if (row == null) {
        LaunchedEffect(flow) { end(null) }
        return
    }
    val proceed = { explained: Boolean -> onFlow(nextAgentFlow(row, data, explained, actions)) }
    when (stage) {
        "explain" -> dev.locus.feature.chat.agents.ExplainSheet(row.spec, onDismiss = { onFlow(null) }) {
            actions.explained()
            proceed(true)
        }
        "where" -> dev.locus.feature.chat.agents.WhereSheet(row, data.project, data.machine, onDismiss = { onFlow(null) }) { host ->
            onFlow(null)
            actions.pick(row.spec.id, host)
        }
        "install" -> {
            val install = data.install?.takeIf { it.agentId == row.spec.id }
            if (install == null) {
                // Dismissed (Done, or Cancel then Done): nothing more to do here.
                LaunchedEffect(flow) { end(null) }
            } else {
                val agentsActions = dev.locus.feature.chat.agents.AgentsActions(
                    onInstall = actions.install,
                    onCancelInstall = actions.cancelInstall,
                    onDismissInstall = actions.dismissInstall,
                    onSignIn = { command -> onFlow(null); actions.openTerminal(command) },
                    onOpenLinux = { onFlow(null); actions.openLinux() },
                )
                // Installed: Start chat (or Sign in, which the agent's chat asks for itself) goes on with the pick.
                dev.locus.feature.chat.agents.InstallSheet(
                    row.spec, install, agentsActions,
                    onSignInAgent = { proceed(data.explained) },
                    onStartChat = { proceed(data.explained) },
                )
            }
        }
        else -> LaunchedEffect(flow) { end(null) }
    }
}
