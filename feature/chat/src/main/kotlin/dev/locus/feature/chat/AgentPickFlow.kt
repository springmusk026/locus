package dev.locus.feature.chat

import dev.locus.core.data.acp.AgentPlace
import dev.locus.feature.chat.agents.AgentRow

/** The flow after [tap] on [row]: Install starts at once when the phone is the only place, else the place is asked. */
internal fun startAgentFlow(tap: AgentTap, row: AgentRow, data: AgentPickerData, actions: AgentPickActions): String? = when {
    tap == AgentTap.PICK -> nextAgentFlow(row, data, data.explained, actions)
    tap == AgentTap.INSTALL && !data.hasMachines -> installAgentFlow(row, actions)
    else -> "where:${row.spec.id}"
}

internal fun installAgentFlow(row: AgentRow, actions: AgentPickActions): String {
    actions.install(row.spec.id)
    return "install:${row.spec.id}"
}

/** The flow once [place] was picked for [row]: the first-time explanation, which keeps the place, or the pick itself. */
internal fun placedAgentFlow(row: AgentRow, place: AgentPlace, explained: Boolean, actions: AgentPickActions): String? {
    if (!explained) return "explain:${row.spec.id}\n${place.hostId.orEmpty()}\n${place.folder.orEmpty()}"
    actions.pick(row.spec.id, place)
    return null
}

/** The agent of flow key [flow]. */
internal fun flowAgent(flow: String): String = flow.substringAfter(':').substringBefore('\n')

/** A flow key with its place: the sheet and agent, the machine, the folder. */
private const val PLACED_PARTS = 3

/** The place [placedAgentFlow] kept in [flow]; null when it wasn't picked yet. */
internal fun flowPlace(flow: String): AgentPlace? =
    flow.split('\n', limit = PLACED_PARTS).takeIf { it.size == PLACED_PARTS }?.let { (_, host, folder) -> AgentPlace(host.ifEmpty { null }, folder.ifEmpty { null }) }

/** The flow after [row] is picked ([agentStep]): the next sheet's key, or null once [AgentPickActions.pick] was called. */
internal fun nextAgentFlow(row: AgentRow, data: AgentPickerData, explained: Boolean, actions: AgentPickActions): String? =
    when (val step = agentStep(row, data, explained)) {
        AgentStep.Explain -> "explain:${row.spec.id}"
        AgentStep.Where -> "where:${row.spec.id}"
        is AgentStep.Start -> {
            actions.pick(row.spec.id, step.place)
            null
        }
        AgentStep.Unavailable -> null
    }
