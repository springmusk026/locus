package dev.locus.feature.chat

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.ExternalAgentSpec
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
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Project
import dev.locus.feature.chat.agents.AgentLogo
import dev.locus.feature.chat.agents.AgentMachine
import dev.locus.feature.chat.agents.AgentRow
import dev.locus.feature.chat.agents.statusLabel

/**
 * What the model sheet's "Coding agents" card needs (docs/design/unified-agent-chats.md, "Picking an agent"): the
 * agents with their state on the phone, the machine the chat's project is linked to, and where the pick goes.
 */
@Immutable
data class AgentPickerData(
    val agents: List<AgentRow> = emptyList(),
    /** The computer the chat's project is linked to (docs/design/remote-execution.md); null outside one, or unlinked. */
    val machine: AgentMachine? = null,
    /** The chat's project, for the folder an agent on the phone works in. */
    val project: Project? = null,
    /** Any computer is set up over SSH: with Linux missing too, the card offers setting up instead. */
    val hasMachines: Boolean = false,
    /** The user has read what an agent chat is (the explanation shows once, before the first). */
    val explained: Boolean = true,
    /** An agent's install, started here or on the Agents screen. */
    val install: AgentInstall? = null,
    /** This chat is being turned into an agent's: Send waits. */
    val adopting: Boolean = false,
    /** Home: the agent the next message starts a chat with; null for a Locus model. */
    val chosen: String? = null,
    /** The chat has messages: a pick starts a new agent chat in the same project. */
    val startsNew: Boolean = false,
    /** Home's composer: the pick is for the chat the next message starts. */
    val home: Boolean = false,
) {
    /** Neither Linux on the phone nor a computer: no agent can run anywhere yet. */
    val nowhere: Boolean
        get() = !hasMachines && agents.none { it.spec.runsOnPhone && it.status != AgentPhoneStatus.LINUX_MISSING }

    /** The agent picked on home, if any. */
    val chosenAgent: AgentRow? get() = chosen?.let { id -> agents.firstOrNull { it.spec.id == id } }
}

/** Where an agent can run for this chat, from its state on the phone and the project's computer. */
internal enum class AgentAccess {
    /** In Locus's Linux on the phone. */
    PHONE,

    /** On the phone or the project's computer: the user picks ([AgentWhere]). */
    BOTH,

    /** Only on the project's computer, over SSH. */
    MACHINE,

    /** It runs on the phone, but Linux isn't set up, and there's no computer. */
    NEEDS_LINUX,

    /** No build for the phone, and the chat's project isn't linked to a computer. */
    NEEDS_COMPUTER,
    ;

    val usable: Boolean get() = this == PHONE || this == BOTH || this == MACHINE
}

/** [row]'s [AgentAccess] given the project's [machine]. Pure. */
internal fun agentAccess(row: AgentRow, machine: AgentMachine?): AgentAccess {
    val phone = row.spec.runsOnPhone && row.status != AgentPhoneStatus.LINUX_MISSING && row.status != AgentPhoneStatus.DESKTOP_ONLY
    return when {
        phone && machine != null -> AgentAccess.BOTH
        phone -> AgentAccess.PHONE
        machine != null -> AgentAccess.MACHINE
        row.spec.runsOnPhone && row.status != AgentPhoneStatus.DESKTOP_ONLY -> AgentAccess.NEEDS_LINUX
        else -> AgentAccess.NEEDS_COMPUTER
    }
}

/** One agent as the sheet lists it: the agent and where it can run here. */
@Immutable
internal data class AgentPickRow(val row: AgentRow, val access: AgentAccess, val chosen: Boolean = false) {
    val id: String get() = row.spec.id

    /** It has install steps for the phone, and isn't there yet: the row offers Install. */
    val installable: Boolean
        get() = row.status == AgentPhoneStatus.NOT_INSTALLED && !row.spec.custom && row.spec.runsOnPhone && (access == AgentAccess.PHONE || access == AgentAccess.BOTH)
}

/**
 * The agents [buildModelPicker] lists for [query] (every word in the name or id), each with its access: every agent
 * without a query, so one that can't run here yet says why rather than missing.
 */
internal fun agentPickRows(data: AgentPickerData, query: String): List<AgentPickRow> {
    val terms = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return data.agents
        .filter { a -> terms.all { t -> t in "${a.spec.name} ${a.spec.id}".lowercase() } }
        .map { AgentPickRow(it, agentAccess(it, data.machine), chosen = it.spec.id == data.chosen) }
}

/** What happens next when an agent is picked: the first-time explanation, where it runs, or start. */
internal sealed interface AgentStep {
    data object Explain : AgentStep

    data object Where : AgentStep

    /** Start it on the phone ([hostId] null) or the computer. */
    data class Start(val hostId: String?) : AgentStep

    /** It can't run here (the row is disabled; a stale pick, say). */
    data object Unavailable : AgentStep
}

/** The step after [row] is picked, given whether the explanation was read. Pure. */
internal fun agentStep(row: AgentRow, data: AgentPickerData, explained: Boolean): AgentStep {
    val access = agentAccess(row, data.machine)
    return when {
        !access.usable -> AgentStep.Unavailable
        !explained -> AgentStep.Explain
        access == AgentAccess.BOTH -> AgentStep.Where
        access == AgentAccess.MACHINE -> AgentStep.Start(data.machine?.hostId)
        else -> AgentStep.Start(null)
    }
}

/**
 * The card's agents from [specs] and their [statuses] on the phone, for a chat in [projectId] ([project]). Legacy
 * agents (Gemini CLI) aren't offered. Pure.
 */
internal fun agentPickerData(
    specs: List<ExternalAgentSpec>,
    statuses: Map<String, AgentPhoneStatus>,
    s: AppSettings,
    project: Project?,
    install: AgentInstall?,
): AgentPickerData {
    val hosts = s.sshHosts.associateBy { it.id }
    val machine = project?.id?.let { s.projectRemotes[it] }?.let { r -> hosts[r.hostId]?.let { AgentMachine(r.hostId, it.alias, r.folder) } }
    return AgentPickerData(
        agents = specs.map { AgentRow(it, statuses[it.id] ?: AgentPhoneStatus.CHECKING) },
        machine = machine,
        project = project,
        hasMachines = s.sshHosts.isNotEmpty(),
        explained = s.externalAgentsExplained,
        install = install,
    )
}

/** What picking an agent does where the composer is; the app's navigation for the card's links. */
class AgentPickActions(
    /** Start (or turn this chat into) a chat with the agent, on the phone ([hostId] null) or the project's computer. */
    val pick: (agentId: String, hostId: String?) -> Unit = { _, _ -> },
    val install: (String) -> Unit = {},
    val cancelInstall: () -> Unit = {},
    val dismissInstall: () -> Unit = {},
    /** The first-time explanation was read. */
    val explained: () -> Unit = {},
    /** The sheet opened: look again how the agents stand (throttled). */
    val refresh: () -> Unit = {},
    val openAgents: () -> Unit = {},
    val openLinux: () -> Unit = {},
    /** The terminal with a sign-in command typed in (after an install, for an agent that signs in there). */
    val openTerminal: (String) -> Unit = {},
) {
    /** These actions with the card's links closing the sheet first ([dismiss]), as the sheet's other links do. */
    fun closing(dismiss: () -> Unit) = AgentPickActions(
        pick, install, cancelInstall, dismissInstall, explained, refresh,
        openAgents = { dismiss(); openAgents() },
        openLinux = { dismiss(); openLinux() },
        openTerminal = openTerminal,
    )
}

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
    LocusCard(Modifier.padding(bottom = Spacing.sm), contentPadding = PaddingValues(0.dp)) {
        if (data.nowhere && !searching) {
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
            return@LocusCard
        }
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
    if (!temporary && rows.isNotEmpty() && !(data.nowhere && !searching)) {
        SectionNote(
            stringResource(
                when {
                    data.home -> R.string.agents_pick_note_home
                    data.startsNew -> R.string.agents_pick_note_new
                    else -> R.string.agents_pick_note_convert
                },
            ),
        )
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
    val stage = flow?.substringBefore(':') ?: return
    val row = data.agents.firstOrNull { it.spec.id == flow.substringAfter(':') }
    if (row == null) {
        LaunchedEffect(flow) { onFlow(null) }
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
                LaunchedEffect(flow) { onFlow(null) }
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
        else -> LaunchedEffect(flow) { onFlow(null) }
    }
}

/** The flow after [row] is picked ([agentStep]): the next sheet's key, or null once [AgentPickActions.pick] was called. */
internal fun nextAgentFlow(row: AgentRow, data: AgentPickerData, explained: Boolean, actions: AgentPickActions): String? =
    when (val step = agentStep(row, data, explained)) {
        AgentStep.Explain -> "explain:${row.spec.id}"
        AgentStep.Where -> "where:${row.spec.id}"
        is AgentStep.Start -> {
            actions.pick(row.spec.id, step.hostId)
            null
        }
        AgentStep.Unavailable -> null
    }
