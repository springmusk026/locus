package dev.locus.feature.chat.agents

import androidx.compose.runtime.Immutable
import dev.locus.core.data.acp.AgentPlace
import dev.locus.core.data.acp.ExternalChatInfo
import dev.locus.core.data.acp.MachineAgent
import dev.locus.core.data.acp.MachineAgentState
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Project

/** One of the user's SSH machines, where agents can run (docs/design/external-agents.md, "Where an agent runs"). */
@Immutable
data class AgentMachine(
    val hostId: String,
    val alias: String,
    /** The folder there the chat's project is linked to (docs/design/remote-execution.md); null without a link. */
    val folder: String? = null,
    /** Its host key was confirmed; until then nothing connects to it. */
    val confirmed: Boolean = true,
)

/** Where agents can run for a chat in one project, or outside projects, and where each ran last there. */
@Immutable
data class AgentWhere(
    /** Every machine, the one the project is linked to first. */
    val machines: List<AgentMachine> = emptyList(),
    /** By machine: the folders agents worked in there without a link, newest first. */
    val recents: Map<String, List<String>> = emptyMap(),
    /** By agent: the place of its most recently used chat. */
    val last: Map<String, AgentPlace> = emptyMap(),
    /** How agents stood on machines when Locus last looked. */
    val states: Map<MachineAgent, MachineAgentState> = emptyMap(),
    /** The place every agent runs in here, whatever it used before: another agent's words in a chat on a machine. */
    val fixed: AgentPlace? = null,
) {
    /** The machine the project is linked to. */
    val linked: AgentMachine? get() = machines.firstOrNull { it.folder != null }

    /** Where [agentId] starts without asking; null when that isn't known yet. A linked project's machine is always its default. */
    fun placeOf(agentId: String): AgentPlace? = fixed ?: linked?.let { AgentPlace(it.hostId) } ?: last[agentId]

    fun machine(hostId: String?): AgentMachine? = machines.firstOrNull { it.hostId == hostId }

    /** The folder [place] means on its machine; null on the phone. */
    fun folderOf(place: AgentPlace): String? = place.folder ?: machine(place.hostId)?.folder
}

/** [AgentWhere] for chats in [projectId] (null: outside projects) from the agents' [chats]. Nothing of it is stored on its own. Pure. */
internal fun agentWhere(s: AppSettings, chats: List<ExternalChatInfo>, projectId: String?, states: Map<MachineAgent, MachineAgentState> = emptyMap()): AgentWhere {
    val link = projectId?.let { s.projectRemotes[it] }
    val machines = s.sshHosts.map { h -> AgentMachine(h.id, h.alias, link?.folder?.takeIf { link.hostId == h.id }, h.fingerprint.isNotBlank()) }
    val known = s.sshHosts.mapTo(HashSet()) { it.id }
    // A place on a machine that's gone isn't one any more.
    val used = chats.sortedByDescending { it.updatedAt }.filter { it.hostId == null || it.hostId in known }
    val linkedFolders = s.projectRemotes.values.mapTo(HashSet()) { it.hostId to it.folder }
    return AgentWhere(
        machines = machines.sortedByDescending { it.folder != null },
        recents = used.filter { c -> c.hostId != null && c.cwd.isNotBlank() && (c.hostId to c.cwd) !in linkedFolders }
            .groupBy({ it.hostId.orEmpty() }, { it.cwd })
            .mapValues { (_, folders) -> folders.distinct().take(MAX_RECENTS) },
        last = used.filter { it.projectId == projectId }.groupBy { it.agentId }
            .mapValues { (_, c) -> c.first().let { if (it.hostId == null) AgentPlace.PHONE else AgentPlace(it.hostId, it.cwd) } },
        states = states,
    )
}

private const val MAX_RECENTS = 5

/** A chat's place as picked in [PlaceSheet]: the machine (null: the phone), the project, and a folder on the machine. */
@Immutable
internal data class PlaceChoice(val hostId: String?, val projectId: String?, val folder: String?) {
    val place: AgentPlace get() = AgentPlace(hostId, folder)
}

/** A folder [PlaceSheet] offers. */
@Immutable
internal data class FolderOption(
    val choice: PlaceChoice,
    /** The project's name, or null for the whole workspace or a folder without a project. */
    val project: String?,
    /** Its path at that place, as the agent sees it. */
    val path: String,
    /** The project's own synced folder on the machine. */
    val synced: Boolean = false,
)

/** What [PlaceSheet] offers: the folders on the phone and on each machine. */
@Immutable
internal data class PlaceOptions(val phone: List<FolderOption>, val machines: List<AgentMachine>, val onMachine: Map<String, List<FolderOption>>) {
    fun folders(hostId: String?): List<FolderOption> = if (hostId == null) phone else onMachine[hostId].orEmpty()
}

/** For a chat in [project], or outside projects with null. */
internal fun placeOptions(where: AgentWhere, project: Project?): PlaceOptions = PlaceOptions(
    phone = listOf(phoneFolder(project)),
    machines = where.machines,
    onMachine = where.machines.associate { m -> m.hostId to listOfNotNull(m.folder?.let { synced(m.hostId, project?.id, project?.name, it) }) + recents(where, m.hostId, project?.id) },
)

/** For the Agents screen, where the folder picks the project: [projects] with the machine each is linked to in [links]. */
internal fun placeOptions(where: AgentWhere, projects: List<Project>, links: Map<String, AgentMachine>, projectId: String?): PlaceOptions = PlaceOptions(
    phone = listOf(phoneFolder(null)) + projects.map(::phoneFolder),
    machines = where.machines,
    onMachine = where.machines.associate { m ->
        val linked = projects.mapNotNull { p -> links[p.id]?.takeIf { it.hostId == m.hostId }?.folder?.let { synced(m.hostId, p.id, p.name, it) } }
        m.hostId to linked.sortedByDescending { it.choice.projectId == projectId } + recents(where, m.hostId, projectId)
    },
)

private fun phoneFolder(p: Project?) = FolderOption(PlaceChoice(null, p?.id, null), p?.name, if (p == null) "/workspace" else "/workspace/${p.folder}")

private fun synced(hostId: String, projectId: String?, name: String?, path: String) = FolderOption(PlaceChoice(hostId, projectId, null), name, path, synced = true)

private fun recents(where: AgentWhere, hostId: String, projectId: String?) = where.recents[hostId].orEmpty().map { machineFolder(hostId, projectId, it) }

/** Folder [path] on [hostId], with no link to a project. */
internal fun machineFolder(hostId: String, projectId: String?, path: String) = FolderOption(PlaceChoice(hostId, projectId, path), null, path)

/** What [PlaceSheet] opens on: [last] when it's still offered, else the phone where [phone] can run it, else the only machine. */
internal fun firstChoice(options: PlaceOptions, last: AgentPlace?, projectId: String?, phone: Boolean): PlaceChoice {
    val machine = options.machines.firstOrNull { it.hostId == last?.hostId && it.confirmed }
    val onlyMachine = options.machines.singleOrNull()?.takeIf { it.confirmed && !phone }
    return when {
        last?.hostId != null && machine != null ->
            options.folders(machine.hostId).firstOrNull { it.choice.folder == last.folder && (last.folder != null || it.choice.projectId == projectId) }?.choice
                ?: PlaceChoice(machine.hostId, projectId, last.folder)
        onlyMachine != null -> options.folders(onlyMachine.hostId).firstOrNull()?.choice ?: PlaceChoice(onlyMachine.hostId, projectId, null)
        else -> PlaceChoice(null, projectId, null)
    }
}
