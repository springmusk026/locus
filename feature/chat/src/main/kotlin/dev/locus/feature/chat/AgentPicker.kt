package dev.locus.feature.chat

import androidx.compose.runtime.Immutable
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Project
import dev.locus.feature.chat.agents.AgentMachine
import dev.locus.feature.chat.agents.AgentRow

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
    /**
     * Neither Linux on the phone nor a computer: no agent can run anywhere yet. An agent that is only for a computer
     * ([AgentPhoneStatus.DESKTOP_ONLY], a withdrawn one not on the phone) doesn't count as running on the phone.
     */
    val nowhere: Boolean
        get() = !hasMachines && agents.none { it.spec.runsOnPhone && it.status != AgentPhoneStatus.LINUX_MISSING && it.status != AgentPhoneStatus.DESKTOP_ONLY }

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

    /** It has install steps for the phone (not a withdrawn agent), and isn't there yet: the row offers Install. */
    val installable: Boolean
        get() = row.status == AgentPhoneStatus.NOT_INSTALLED && !row.spec.custom && row.spec.runsOnPhone && !row.spec.phoneWithdrawn &&
            (access == AgentAccess.PHONE || access == AgentAccess.BOTH)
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

/** The model sheet's two tabs (docs/design/model-picker.md, "Coding agents"). */
internal enum class PickerTab { Models, Agents }

/** Whether the sheet shows "Models | Coding agents": agents are offered here, and there are some or a computer to run them on. */
internal fun agentsTabShown(data: AgentPickerData?): Boolean = data != null && (data.agents.isNotEmpty() || data.hasMachines)

/** The tab the sheet opens on: Coding agents for `/acp` ([agentsFirst]) or when an agent is already picked (home). */
internal fun initialPickerTab(data: AgentPickerData?, agentsFirst: Boolean): PickerTab =
    if (agentsTabShown(data) && (agentsFirst || data?.chosen != null)) PickerTab.Agents else PickerTab.Models

/**
 * The Coding agents tab: agents that can be picked now, ready ones first ([ready]); agents not on the phone yet, behind
 * "More agents" ([more]); and agents that can't run here, last, each saying why ([unavailable]).
 */
@Immutable
internal data class AgentTab(val ready: List<AgentPickRow>, val more: List<AgentPickRow>, val unavailable: List<AgentPickRow>) {
    val count: Int get() = ready.size + more.size + unavailable.size
}

/** [agentPickRows] for [query], grouped and ordered for the tab. Pure. */
internal fun agentTab(data: AgentPickerData, query: String): AgentTab {
    val rows = agentPickRows(data, query)
    val notInstalled = { r: AgentPickRow -> r.row.status == AgentPhoneStatus.NOT_INSTALLED && r.access != AgentAccess.MACHINE }
    return AgentTab(
        ready = rows.filter { it.access.usable && !notInstalled(it) }.sortedBy(::readiness),
        more = rows.filter { it.access.usable && notInstalled(it) },
        unavailable = rows.filterNot { it.access.usable },
    )
}

/** How soon [r] can take a message: connected or signed in first, then installed, then waiting on a sign-in or a check. */
private fun readiness(r: AgentPickRow): Int =
    READINESS.indexOfFirst { it(r) }.let { if (it < 0) READINESS.size else it }

/** [readiness]'s order, soonest first; an agent matching none comes after them all. */
private val READINESS: List<(AgentPickRow) -> Boolean> = listOf(
    { it.row.status == AgentPhoneStatus.RUNNING },
    { it.row.status == AgentPhoneStatus.READY },
    { it.row.status == AgentPhoneStatus.READY_NO_SIGN_IN },
    { it.access == AgentAccess.MACHINE },
    { it.row.status == AgentPhoneStatus.INSTALLED || it.row.status == AgentPhoneStatus.CHECKING_SIGN_IN },
    { it.row.status == AgentPhoneStatus.NEEDS_SIGN_IN },
)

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
