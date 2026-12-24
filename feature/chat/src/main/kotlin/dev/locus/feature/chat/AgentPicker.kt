package dev.locus.feature.chat

import androidx.compose.runtime.Immutable
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.AgentPlace
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.ExternalChatInfo
import dev.locus.core.data.acp.MachineAgent
import dev.locus.core.data.acp.MachineAgentState
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Project
import dev.locus.feature.chat.agents.AgentRow
import dev.locus.feature.chat.agents.AgentWhere
import dev.locus.feature.chat.agents.onFreeModels
import dev.locus.feature.chat.agents.agentWhere

/**
 * What the model sheet's "Coding agents" card needs (docs/design/unified-agent-chats.md, "Picking an agent"): the
 * agents with their state on the phone, the machines they can run on, and where the pick goes.
 */
@Immutable
data class AgentPickerData(
    val agents: List<AgentRow> = emptyList(),
    /** The user's machines, and where each agent ran last for this chat's project. */
    val where: AgentWhere = AgentWhere(),
    /** The chat's project, for the folder an agent on the phone works in. */
    val project: Project? = null,
    /** The user has read what an agent chat is (the explanation shows once, before the first). */
    val explained: Boolean = true,
    /** An agent's install, started here or on the Agents screen. */
    val install: AgentInstall? = null,
    /** This chat is being turned into an agent's: Send waits. */
    val adopting: Boolean = false,
    /** Home: the agent the next message starts a chat with; null for a Locus model. */
    val chosen: String? = null,
    /** Home: where [chosen] runs; null for its usual place. */
    val chosenPlace: AgentPlace? = null,
    /** The chat has messages: a pick starts a new agent chat in the same project. */
    val startsNew: Boolean = false,
    /** Home's composer: the pick is for the chat the next message starts. */
    val home: Boolean = false,
) {
    /** Any computer is set up over SSH: with Linux missing too, the card offers setting up instead. */
    val hasMachines: Boolean get() = where.machines.isNotEmpty()

    /**
     * Neither Linux on the phone nor a computer: no agent can run anywhere yet. An agent that is only for a computer
     * ([AgentPhoneStatus.DESKTOP_ONLY], a withdrawn one not on the phone) doesn't count as running on the phone.
     */
    val nowhere: Boolean
        get() = !hasMachines && agents.none { it.spec.runsOnPhone && it.status != AgentPhoneStatus.LINUX_MISSING && it.status != AgentPhoneStatus.DESKTOP_ONLY }

    /** The agent picked on home, if any. */
    val chosenAgent: AgentRow? get() = chosen?.let { id -> agents.firstOrNull { it.spec.id == id } }
}

/** Where an agent can run, from its state on the phone and whether there are machines. */
internal enum class AgentAccess {
    /** In Locus's Linux on the phone. */
    PHONE,

    /** On the phone or a machine: the user picks, once ([AgentWhere.placeOf]). */
    BOTH,

    /** Only on a machine, over SSH. */
    MACHINE,

    /** It runs on the phone, but Linux isn't set up, and there's no computer. */
    NEEDS_LINUX,

    /** No build for the phone, and there's no machine. */
    NEEDS_COMPUTER,
    ;

    val usable: Boolean get() = this == PHONE || this == BOTH || this == MACHINE
}

/** [row]'s [AgentAccess], given whether there are [machines]. Pure. */
internal fun agentAccess(row: AgentRow, machines: Boolean): AgentAccess {
    val phone = row.spec.runsOnPhone && row.status != AgentPhoneStatus.LINUX_MISSING && row.status != AgentPhoneStatus.DESKTOP_ONLY
    return when {
        phone && machines -> AgentAccess.BOTH
        phone -> AgentAccess.PHONE
        machines -> AgentAccess.MACHINE
        row.spec.runsOnPhone && row.status != AgentPhoneStatus.DESKTOP_ONLY -> AgentAccess.NEEDS_LINUX
        else -> AgentAccess.NEEDS_COMPUTER
    }
}

/** Where [row] starts here without asking: its usual place, or the phone when there's no machine; null: the user is asked. Pure. */
internal fun usualPlace(row: AgentRow, where: AgentWhere): AgentPlace? {
    val access = agentAccess(row, where.machines.isNotEmpty())
    val known = where.placeOf(row.spec.id)?.takeIf { it.hostId != null || access == AgentAccess.PHONE || access == AgentAccess.BOTH }
    return known ?: AgentPlace.PHONE.takeIf { access == AgentAccess.PHONE }
}

/** One agent as the sheet lists it: the agent, where it can run, and where a pick starts it (null: it asks). */
@Immutable
internal data class AgentPickRow(val row: AgentRow, val access: AgentAccess, val chosen: Boolean = false, val place: AgentPlace? = null) {
    val id: String get() = row.spec.id

    val onMachine: Boolean get() = place?.hostId != null

    /** It has install steps for the phone (not a withdrawn agent), and isn't there yet: the row offers Install. */
    val installable: Boolean
        get() = row.status == AgentPhoneStatus.NOT_INSTALLED && !row.spec.custom && row.spec.runsOnPhone && !row.spec.phoneWithdrawn &&
            !onMachine && (access == AgentAccess.PHONE || access == AgentAccess.BOTH)
}

/**
 * The agents [buildModelPicker] lists for [query] (every word in the name or id), each with its access: every agent
 * without a query, so one that can't run here yet says why rather than missing.
 */
internal fun agentPickRows(data: AgentPickerData, query: String): List<AgentPickRow> {
    val terms = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return data.agents
        .filter { a -> terms.all { t -> t in "${a.spec.name} ${a.spec.id}".lowercase() } }
        .map { a ->
            val chosen = a.spec.id == data.chosen
            AgentPickRow(a, agentAccess(a, data.hasMachines), chosen, data.chosenPlace.takeIf { chosen } ?: usualPlace(a, data.where))
        }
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
    val notInstalled = { r: AgentPickRow -> r.row.status == AgentPhoneStatus.NOT_INSTALLED && r.access != AgentAccess.MACHINE && !r.onMachine }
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
    { it.access == AgentAccess.MACHINE || it.onMachine },
    { it.row.status == AgentPhoneStatus.INSTALLED || it.row.status == AgentPhoneStatus.CHECKING_SIGN_IN },
    { it.row.status == AgentPhoneStatus.NEEDS_SIGN_IN },
)

/** What happens next when an agent is picked: the first-time explanation, where it runs, or start. */
internal sealed interface AgentStep {
    data object Explain : AgentStep

    /** Ask where it runs ([dev.locus.feature.chat.agents.PlaceSheet]). */
    data object Where : AgentStep

    data class Start(val place: AgentPlace) : AgentStep

    /** It can't run here (the row is disabled; a stale pick, say). */
    data object Unavailable : AgentStep
}

/** The step after [row] is picked, given whether the explanation was read. The same place as last time is never asked again. Pure. */
internal fun agentStep(row: AgentRow, data: AgentPickerData, explained: Boolean): AgentStep {
    val place = usualPlace(row, data.where)
    return when {
        !agentAccess(row, data.hasMachines).usable -> AgentStep.Unavailable
        !explained -> AgentStep.Explain
        place != null -> AgentStep.Start(place)
        else -> AgentStep.Where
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
    where: AgentWhere,
): AgentPickerData = AgentPickerData(
    agents = specs.map { AgentRow(it, statuses[it.id] ?: AgentPhoneStatus.CHECKING) },
    where = where,
    project = project,
    explained = s.externalAgentsExplained,
    install = install,
)

/** What [dev.locus.core.data.acp.ExternalAgents] knows of the agents, for the picker: the agents, their state on the phone, their chats and their state on machines. */
internal class AgentsKnown(
    val specs: List<ExternalAgentSpec>,
    val statuses: Map<String, AgentPhoneStatus>,
    val chats: List<ExternalChatInfo>,
    val states: Map<MachineAgent, MachineAgentState>,
) {
    fun picker(s: AppSettings, project: Project?, install: AgentInstall?): AgentPickerData =
        agentPickerData(specs, statuses, s, project, install, agentWhere(s, chats, project?.id, states))
}

/** What picking an agent does where the composer is; the app's navigation for the card's links. */
class AgentPickActions(
    /** Start (or turn this chat into) a chat with the agent in that place. */
    val pick: (agentId: String, place: AgentPlace) -> Unit = { _, _ -> },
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

/** What was tapped on an agent's row: the agent, its Install, or the button that changes where it runs. */
enum class AgentTap { PICK, INSTALL, PLACE }

/** Whether it is ready where it runs on its free models, which its chip has no room to say. */
internal fun AgentPickRow.onFreeModels(where: AgentWhere): Boolean {
    val host = place?.hostId
    return when {
        !access.usable -> false
        host != null -> where.states[MachineAgent(id, host)]?.onFreeModels == true
        else -> access != AgentAccess.MACHINE && row.status == AgentPhoneStatus.READY_NO_SIGN_IN
    }
}
