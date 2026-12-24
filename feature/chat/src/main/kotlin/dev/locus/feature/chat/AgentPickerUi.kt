package dev.locus.feature.chat

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.AgentPlace
import dev.locus.core.data.acp.MachineAgent
import dev.locus.core.designsystem.AddRow
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Stroke
import dev.locus.core.designsystem.Tone
import dev.locus.feature.chat.agents.AgentLogo
import dev.locus.feature.chat.agents.AgentWhere
import dev.locus.feature.chat.agents.FreeModelsLine
import dev.locus.feature.chat.agents.machineChip
import dev.locus.feature.chat.agents.placeLine
import dev.locus.feature.chat.agents.statusChip

/**
 * The model sheet's Coding agents tab (docs/design/model-picker.md, "Coding agents"): what a pick does here, as its
 * caption; agents that can be picked, ready ones first; agents not on the phone yet behind "More agents", with Install;
 * agents that can't run here last, each saying why. With nowhere for any agent to run, it offers setting one up.
 */
@Composable
internal fun AgentsTab(
    tab: AgentTab,
    data: AgentPickerData,
    temporary: Boolean,
    searching: Boolean,
    onPick: (AgentPickRow) -> Unit,
    onInstall: (AgentPickRow) -> Unit,
    onPlace: (AgentPickRow) -> Unit,
    actions: AgentPickActions,
) {
    val setUp = data.nowhere && !searching
    val caption = when {
        temporary -> R.string.agents_pick_temporary
        setUp || tab.count == 0 -> null
        else -> agentPickNote(data)
    }
    if (caption != null) SectionNote(stringResource(caption))
    if (setUp) {
        LocusCard(contentPadding = PaddingValues(0.dp)) { AgentsSetUpRows(temporary, actions) }
        return
    }
    val row: @Composable (AgentPickRow) -> Unit = { r ->
        AgentPickListRow(r, data.where, enabled = !temporary, onPick = { onPick(r) }, onInstall = { onInstall(r) }, onPlace = { onPlace(r) }.takeIf { data.hasMachines })
    }
    if (tab.ready.isNotEmpty()) AgentCard(tab.ready, row)
    if (tab.more.isNotEmpty()) MoreAgents(tab.more, open = searching, row)
    if (tab.unavailable.isNotEmpty()) {
        SectionLabel(stringResource(R.string.agents_pick_unavailable))
        AgentCard(tab.unavailable, row)
    }
    if (!temporary && !searching) {
        LocusCard(contentPadding = PaddingValues(0.dp)) {
            // One link for every agent that waits on Linux: a link inside a row that can't be picked would read as part of it.
            if (tab.unavailable.any { it.access == AgentAccess.NEEDS_LINUX }) {
                AddRow(stringResource(R.string.agents_set_up_linux), icon = LocusIcons.Terminal, onClick = actions.openLinux)
                GroupDivider(inset = 0.dp)
            }
            AddRow(stringResource(R.string.agents_pick_manage), icon = LocusIcons.Settings, onClick = actions.openAgents)
        }
    }
}

@Composable
private fun AgentCard(rows: List<AgentPickRow>, row: @Composable (AgentPickRow) -> Unit) {
    LocusCard(contentPadding = PaddingValues(0.dp)) {
        rows.forEachIndexed { i, r ->
            if (i > 0) GroupDivider(inset = Spacing.lg)
            row(r)
        }
    }
}

/** Agents not on the phone yet, folded under one row (open while searching, so a match is never hidden). */
@Composable
private fun MoreAgents(rows: List<AgentPickRow>, open: Boolean, row: @Composable (AgentPickRow) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val shown = open || expanded
    val names = rows.joinToString(", ") { it.row.spec.name }
    val stateLabel = stringResource(if (shown) R.string.chat_modelsheet_expanded else R.string.chat_modelsheet_collapsed)
    LocusCard(contentPadding = PaddingValues(0.dp)) {
        ListRow(
            title = stringResource(R.string.agents_pick_more),
            subtitle = names,
            subtitleMaxLines = if (shown) 3 else 1,
            onClick = if (open) null else ({ expanded = !expanded }),
            modifier = Modifier.semantics { stateDescription = stateLabel },
            leading = { dev.locus.core.designsystem.IconTile(LocusIcons.Import, size = IconSize.tileSmall) },
            trailing = {
                if (!open) {
                    Icon(
                        LocusIcons.Disclosure,
                        contentDescription = null,
                        modifier = Modifier.rotate(if (shown) CHEVRON_UP else CHEVRON_DOWN),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
        )
        if (shown) {
            rows.forEach { r ->
                GroupDivider(inset = 0.dp)
                row(r)
            }
        }
    }
}

/** What a pick does here, said at the top of the tab. */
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

/** The agent picked on home, pinned on top of the sheet: its logo, its name, and where it runs. */
@Composable
internal fun CurrentAgentCard(r: AgentPickRow, where: AgentWhere) {
    LocusCard(contentPadding = PaddingValues(0.dp)) {
        ListRow(
            title = r.row.spec.name,
            subtitle = stringResource(R.string.agents_pick_current, pickWhere(r, where)),
            titleMaxLines = 2,
            subtitleMaxLines = 2,
            leading = { AgentLogo(r.row.spec, size = IconSize.tileSmall) },
        )
    }
}

/**
 * One agent on one line: logo, name, where it runs (or why it can't, at full contrast), and its state or Install at
 * the end. The picked one (home) has the check and the accent outline. One that can't run here isn't a button.
 * With machines, where it runs is a chip of its own that changes it ([onPlace]; null where the phone is the only place).
 * Without a place yet the row itself asks.
 */
@Composable
private fun AgentPickListRow(r: AgentPickRow, where: AgentWhere, enabled: Boolean, onPick: () -> Unit, onInstall: () -> Unit, onPlace: (() -> Unit)?) {
    val (label, tone) = agentChip(r, where)
    val free = r.onFreeModels(where)
    val inUse = stringResource(R.string.chat_modelsheet_in_use)
    val usable = r.access.usable
    val changeable = r.place?.takeIf { usable && onPlace != null }
    ListRow(
        title = r.row.spec.name,
        subtitle = if (changeable == null) pickWhere(r, where) else null,
        subtitleMaxLines = 2,
        titleMaxLines = 2,
        onClick = onPick.takeIf { usable },
        enabled = enabled,
        modifier = Modifier
            .then(if (r.chosen) Modifier.border(Stroke.regular, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.medium) else Modifier)
            .semantics {
                selected = r.chosen
                if (r.chosen) stateDescription = inUse
            },
        leading = { AgentLogo(r.row.spec, size = IconSize.tileSmall) },
        meta = if (changeable == null && !free) null else {
            {
                if (free) FreeModelsLine()
                if (changeable != null) PlaceChip(r.row.spec.name, changeable, where, enabled) { onPlace?.invoke() }
            }
        },
        trailing = {
            when {
                // One that can't run here says why in its line; a chip would say it again.
                !usable -> Unit
                enabled && r.installable -> LocusChip(stringResource(R.string.agents_install), tone = Tone.Brand, icon = LocusIcons.Import, onClick = onInstall)
                else -> LocusChip(label, tone = tone, dot = r.row.status == AgentPhoneStatus.RUNNING)
            }
            if (r.chosen) Icon(LocusIcons.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(IconSize.medium))
        },
    )
}

/** Where [agent] runs, by the machine's and the folder's names; TalkBack hears the whole path and what a tap does. */
@Composable
private fun PlaceChip(agent: String, place: AgentPlace, where: AgentWhere, enabled: Boolean, onClick: () -> Unit) {
    val machine = place.hostId != null
    LocusChip(
        text = placeLine(place, where, short = true),
        icon = if (machine) LocusIcons.Server else LocusIcons.Phone,
        enabled = enabled,
        onClick = onClick,
        contentDescription = placeLine(place, where) + ". " + stringResource(R.string.agents_place_change, agent),
    )
}

/** The row's state where it runs: the phone's ("Ready", "Needs sign-in"…), or the machine's as last seen, else "Runs over SSH". */
@Composable
private fun agentChip(r: AgentPickRow, where: AgentWhere): Pair<String, Tone> {
    val host = r.place?.hostId
    val seen = host?.let { where.states[MachineAgent(r.id, it)] }?.takeIf { it.status != null }
    return when {
        seen != null -> machineChip(seen)
        host != null || r.access == AgentAccess.MACHINE -> stringResource(R.string.agents_pick_over_ssh) to Tone.Info
        else -> statusChip(r.row.status)
    }
}

/** Where a pick runs the agent for this chat, that it asks, or why it can't run. */
@Composable
private fun pickWhere(r: AgentPickRow, where: AgentWhere): String = when {
    r.access == AgentAccess.NEEDS_LINUX -> stringResource(R.string.agents_pick_needs_linux)
    r.access == AgentAccess.NEEDS_COMPUTER -> stringResource(R.string.agents_pick_needs_computer)
    else -> r.place?.let { placeLine(it, where) } ?: stringResource(R.string.agents_place_ask)
}

/**
 * The steps after an agent is picked (from the sheet or a `/` command), one sheet at a time: the first-time
 * explanation, where it runs when that isn't known, and an install on the phone (then the pick goes on there).
 * [flow] is "explain:<id>", "where:<id>" or "install:<id>" ([startAgentFlow]); [onFlow] moves it on, null when done.
 */
@Composable
internal fun AgentPickFlow(flow: String?, data: AgentPickerData, actions: AgentPickActions, onFlow: (String?) -> Unit) {
    // The steps' end from an effect (the agent removed meanwhile, the install sheet dismissed).
    val end by androidx.compose.runtime.rememberUpdatedState(onFlow)
    val stage = flow?.substringBefore(':') ?: return
    val row = data.agents.firstOrNull { it.spec.id == flowAgent(flow) }
    if (row == null) {
        LaunchedEffect(flow) { end(null) }
        return
    }
    val proceed = { explained: Boolean -> onFlow(nextAgentFlow(row, data, explained, actions)) }
    when (stage) {
        "explain" -> dev.locus.feature.chat.agents.ExplainSheet(row.spec, onDismiss = { onFlow(null) }) {
            actions.explained()
            val place = flowPlace(flow)
            if (place != null) onFlow(placedAgentFlow(row, place, explained = true, actions)) else proceed(true)
        }
        "where" -> dev.locus.feature.chat.agents.PlaceSheet(
            row, dev.locus.feature.chat.agents.placeOptions(data.where, data.project), data.where,
            projectId = data.project?.id,
            last = data.chosenPlace.takeIf { data.chosen == row.spec.id } ?: data.where.placeOf(row.spec.id),
            action = stringResource(if (data.home) R.string.agents_place_use else R.string.agents_start),
            onDismiss = { onFlow(null) },
            onInstall = { onFlow(installAgentFlow(row, actions)) },
        ) { choice -> onFlow(placedAgentFlow(row, choice.place, data.explained, actions)) }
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
                    onSignInAgent = { onFlow(placedAgentFlow(row, AgentPlace.PHONE, data.explained, actions)) },
                    onStartChat = { onFlow(placedAgentFlow(row, AgentPlace.PHONE, data.explained, actions)) },
                )
            }
        }
        else -> LaunchedEffect(flow) { end(null) }
    }
}
