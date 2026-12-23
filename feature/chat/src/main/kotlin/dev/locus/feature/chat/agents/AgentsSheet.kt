package dev.locus.feature.chat.agents

import androidx.compose.runtime.Composable
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.MachineAgent
import dev.locus.core.data.acp.AgentSignIn

/** The sheets the screen opens, one at a time. */
internal sealed interface AgentsSheet {
    /** The agent the sheet is about; null only for a new custom agent. */
    val agentId: String?

    data class Details(override val agentId: String) : AgentsSheet

    /** Where it runs; [hostId]: open on that machine. */
    data class Start(override val agentId: String, val hostId: String?) : AgentsSheet

    /** The agent on one machine, and signing in there ([signIn]). */
    data class Machine(override val agentId: String, val hostId: String, val signIn: Boolean) : AgentsSheet
    data class Explain(override val agentId: String, val hostId: String?) : AgentsSheet
    data class Custom(override val agentId: String?) : AgentsSheet
    data class Remove(override val agentId: String) : AgentsSheet

    /** Signing in on the phone; [start] is the chat to start there once signed in. */
    data class SignIn(override val agentId: String, val start: PlaceChoice?) : AgentsSheet
    data class SignOut(override val agentId: String) : AgentsSheet

    /** The agent's earlier sessions in the screen's folder. */
    data class Sessions(override val agentId: String) : AgentsSheet
}

internal fun sheetOf(key: String): AgentsSheet? {
    // "<sheet>:<agent id>", and for some ":<more>": a machine, or the project ("<id>|") a sign-in goes on with.
    val id = key.substringAfter(':').substringBefore(':')
    val more = key.substringAfter(':').substringAfter(':', "").ifEmpty { null }
    return when (key.substringBefore(':')) {
        "signin" -> AgentsSheet.SignIn(id, more?.let { PlaceChoice(null, it.substringBefore('|').ifEmpty { null }, null) })
        "machine", "machinesignin" -> more?.let { AgentsSheet.Machine(id, it, signIn = key.startsWith("machinesignin:")) }
        "signout" -> AgentsSheet.SignOut(id)
        "details" -> AgentsSheet.Details(id)
        "start" -> AgentsSheet.Start(id, more)
        "explain" -> AgentsSheet.Explain(id, more)
        "custom" -> AgentsSheet.Custom(id.ifEmpty { null })
        "remove" -> AgentsSheet.Remove(id)
        "sessions" -> AgentsSheet.Sessions(id)
        else -> null
    }
}

/** The install on a machine, over whatever else is open; then its sign-in or a chat there. */
@Composable
internal fun MachineInstall(install: AgentInstall, state: AgentsUiState, where: AgentWhere, actions: AgentsActions, go: (String?) -> Unit) {
    val spec = state.agents.firstOrNull { it.spec.id == install.agentId }?.spec ?: return
    val at = MachineAgent(spec.id, install.hostId.orEmpty())
    MachineInstallSheet(
        spec, where.machine(at.hostId)?.alias.orEmpty(), install,
        onCancel = actions.machines.onCancelInstall,
        onDismiss = actions.machines.onDismissInstall,
        onRetry = { actions.machines.onInstall(at) },
        onSignIn = { go("machinesignin:${at.agentId}:${at.hostId}") },
        onStartChat = { go("start:${at.agentId}:${at.hostId}") },
    )
}

/** The agent on one machine, or signing in there. */
@Composable
internal fun MachineSheets(row: AgentRow, sheet: AgentsSheet.Machine, state: AgentsUiState, projectId: String?, signIn: AgentSignIn?, actions: AgentsActions, go: (String?) -> Unit) {
    val spec = row.spec
    val at = MachineAgent(spec.id, sheet.hostId)
    val where = state.whereIn(projectId)
    // Removed meanwhile: no sheet.
    val machine = where.machine(sheet.hostId) ?: return
    val back = "machine:${spec.id}:${sheet.hostId}"
    if (sheet.signIn) {
        val base = actions.machines.signIn(at)
        SignInSheet(
            spec, signIn?.takeIf { it.agentId == spec.id && it.hostId == sheet.hostId },
            SignInActions(
                onStart = base.onStart, onSubmit = base.onSubmit, onAnswer = base.onAnswer, onCancel = base.onCancel,
                onDismiss = { base.onDismiss(); go(back) },
                onSignedIn = { base.onDismiss(); go(back) },
            ),
            machine = machine.alias,
        )
    } else {
        MachineAgentSheet(
            spec, machine, where.states[at], denied = projectId in state.deniedIn,
            MachineAgentActions(
                onCheck = { force -> actions.machines.onCheck(at, force) },
                onInstall = { actions.machines.onInstall(at) },
                onSignIn = { go("machinesignin:${spec.id}:${sheet.hostId}") },
                onStart = { go(if (state.explained) "start:${spec.id}:${sheet.hostId}" else "explain:${spec.id}:${sheet.hostId}") },
            ),
            onDismiss = { go(null) },
        )
    }
}
