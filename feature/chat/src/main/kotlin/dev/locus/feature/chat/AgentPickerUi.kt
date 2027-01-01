package dev.locus.feature.chat

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.AgentPlace
import dev.locus.core.data.acp.MachineAgent
import dev.locus.core.designsystem.AddRow
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.isLargeFont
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
        AgentsSetUp(temporary, actions)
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
        JoinedList {
            // One link for every agent that waits on Linux: a link inside a row that can't be picked would read as part of it.
            if (tab.unavailable.any { it.access == AgentAccess.NEEDS_LINUX }) {
                piece { AddRow(stringResource(R.string.agents_set_up_linux), icon = LocusIcons.Terminal, onClick = actions.openLinux) }
            }
            piece { AddRow(stringResource(R.string.agents_pick_manage), icon = LocusIcons.Settings, onClick = actions.openAgents) }
        }
    }
}

@Composable
private fun AgentCard(rows: List<AgentPickRow>, row: @Composable (AgentPickRow) -> Unit) {
    JoinedList {
        rows.forEach { r ->
            piece(pickedFill(r.chosen)) { row(r) }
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
    JoinedList {
        piece {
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
        }
        if (shown) rows.forEach { r -> piece { row(r) } }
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
private fun AgentsSetUp(temporary: Boolean, actions: AgentPickActions) = JoinedList {
    piece {
        ListRow(
            title = stringResource(R.string.agents_pick_setup_title),
            subtitle = stringResource(R.string.agents_pick_setup_body),
            subtitleMaxLines = 4,
            titleMaxLines = 2,
            onClick = actions.openAgents,
            enabled = !temporary,
            leading = { dev.locus.core.designsystem.IconTile(LocusIcons.Terminal) },
        )
    }
    if (!temporary) piece { AddRow(stringResource(R.string.agents_pick_manage), icon = LocusIcons.Settings, onClick = actions.openAgents) }
}

/** The agent picked on home, pinned on top of the sheet: its logo, its name, and where it runs. */
@Composable
internal fun CurrentAgentCard(r: AgentPickRow, where: AgentWhere) {
    JoinedList {
        piece {
            ListRow(
                title = r.row.spec.name,
                subtitle = stringResource(R.string.agents_pick_current, pickWhere(r, where)),
                titleMaxLines = 2,
                subtitleMaxLines = 2,
                leading = { AgentLogo(r.row.spec, size = IconSize.tileSmall) },
            )
        }
    }
}

/**
 * One agent on one line: logo, name, where it runs (or why it can't, at full contrast), and its state or Install at
 * the end, or under them at a large font. The picked one (home) has the check, on a piece in the accent's wash ([pickedFill]). One that can't run here isn't a button.
 * With machines, where it runs is a chip of its own that changes it ([onPlace]; null where the phone is the only place).
 * Without a place yet the row itself asks.
 */
@Composable
private fun AgentPickListRow(r: AgentPickRow, where: AgentWhere, enabled: Boolean, onPick: () -> Unit, onInstall: () -> Unit, onPlace: (() -> Unit)?) {
    val free = r.onFreeModels(where)
    val inUse = stringResource(R.string.chat_modelsheet_in_use)
    val usable = r.access.usable
    val changeable = r.place?.takeIf { usable && onPlace != null }
    val large = isLargeFont()
    // One that can't run here says why in its line; a chip would say it again.
    val state: (@Composable () -> Unit)? = if (usable) ({ AgentStateChip(r, where, enabled, faded = large, onInstall) }) else null
    // Beside a large title it was cut to "Need…".
    val under = state.takeIf { large }
    ListRow(
        title = r.row.spec.name,
        subtitle = if (changeable == null) pickWhere(r, where) else null,
        subtitleMaxLines = 2,
        titleMaxLines = 2,
        onClick = onPick.takeIf { usable },
        enabled = enabled,
        modifier = Modifier.semantics {
            selected = r.chosen
            if (r.chosen) stateDescription = inUse
        },
        leading = { AgentLogo(r.row.spec, size = IconSize.tileSmall) },
        meta = if (changeable == null && !free && under == null) null else {
            {
                if (free) FreeModelsLine()
                if (changeable != null) PlaceChip(r.row.spec.name, changeable, where, enabled, picked = r.chosen) { onPlace?.invoke() }
                under?.invoke()
            }
        },
        trailing = {
            if (under == null) state?.invoke()
            if (r.chosen) Icon(LocusIcons.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(IconSize.medium))
        },
    )
}

/** The agent's state, or Install. At the row's end the row fades it with the rest; under the title it is [faded] here. */
@Composable
private fun AgentStateChip(r: AgentPickRow, where: AgentWhere, enabled: Boolean, faded: Boolean, onInstall: () -> Unit) {
    val (label, tone) = agentChip(r, where)
    if (enabled && r.installable) {
        LocusChip(stringResource(R.string.agents_install), tone = Tone.Brand, icon = LocusIcons.Import, onClick = onInstall)
    } else {
        LocusChip(label, tone = tone, dot = r.row.status == AgentPhoneStatus.RUNNING, enabled = enabled || !faded)
    }
}

/** Where [agent] runs, by the machine's and the folder's names; TalkBack hears the whole path and what a tap does. */
@Composable
private fun PlaceChip(agent: String, place: AgentPlace, where: AgentWhere, enabled: Boolean, picked: Boolean, onClick: () -> Unit) {
    val machine = place.hostId != null
    LocusChip(
        text = placeLine(place, where, short = true),
        icon = if (machine) LocusIcons.Server else LocusIcons.Phone,
        // Grey on the picked row's wash is too faint to read.
        tone = if (picked) Tone.Brand else Tone.Neutral,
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
        host != null || r.access == AgentAccess.MACHINE -> stringResource(R.string.agents_pick_over_ssh) to Tone.Neutral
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
