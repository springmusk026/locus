package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentPlace
import dev.locus.core.designsystem.SheetPages
import dev.locus.feature.chat.agents.AgentRow
import dev.locus.feature.chat.agents.AgentsActions
import dev.locus.feature.chat.agents.ExplainSheet
import dev.locus.feature.chat.agents.InstallSheet
import dev.locus.feature.chat.agents.PlaceSheet
import dev.locus.feature.chat.agents.placeOptions

/**
 * The steps after an agent is picked (from the sheet or a `/` command), one sheet at a time: the first-time
 * explanation, where it runs when that isn't known, and an install on the phone (then the pick goes on there).
 * [flow] is "explain:<id>", "where:<id>" or "install:<id>" ([startAgentFlow]); [onFlow] moves it on, null when done.
 */
@Composable
internal fun AgentPickFlow(flow: String?, data: AgentPickerData, actions: AgentPickActions, onFlow: (String?) -> Unit) {
    // The steps' end from an effect (the agent removed meanwhile, the install sheet dismissed).
    val end by rememberUpdatedState(onFlow)
    val step = flow?.let { pickStep(it, data) }
    // The agent removed meanwhile, or its install dismissed (Done, or Cancel then Done): nothing more to do here.
    if (flow != null && step == null) LaunchedEffect(flow) { end(null) }
    SheetPages(step, page = PickStep::stage) { PickStepSheet(it, data, actions, onFlow) }
}

/** A step of the pick with what it's about, which its sheet keeps while it slides away. */
private data class PickStep(val flow: String, val stage: String, val row: AgentRow, val install: AgentInstall?)

/** The step [flow] names, or null when there's nothing left to show for it. */
private fun pickStep(flow: String, data: AgentPickerData): PickStep? {
    val row = data.agents.firstOrNull { it.spec.id == flowAgent(flow) } ?: return null
    val step = PickStep(flow, flow.substringBefore(':'), row, data.install?.takeIf { it.agentId == row.spec.id })
    return step.takeIf { it.stage == "explain" || it.stage == "where" || (it.stage == "install" && it.install != null) }
}

@Composable
private fun PickStepSheet(step: PickStep, data: AgentPickerData, actions: AgentPickActions, onFlow: (String?) -> Unit) {
    val row = step.row
    val proceed = { explained: Boolean -> onFlow(nextAgentFlow(row, data, explained, actions)) }
    when (step.stage) {
        "explain" -> ExplainSheet(row.spec, onDismiss = { onFlow(null) }) {
            actions.explained()
            val place = flowPlace(step.flow)
            if (place != null) onFlow(placedAgentFlow(row, place, explained = true, actions)) else proceed(true)
        }
        "where" -> PlaceSheet(
            row, placeOptions(data.where, data.project), data.where,
            projectId = data.project?.id,
            last = data.chosenPlace.takeIf { data.chosen == row.spec.id } ?: data.where.placeOf(row.spec.id),
            action = stringResource(if (data.home) R.string.agents_place_use else R.string.agents_start),
            onDismiss = { onFlow(null) },
            onInstall = { onFlow(installAgentFlow(row, actions)) },
        ) { choice -> onFlow(placedAgentFlow(row, choice.place, data.explained, actions)) }
        "install" -> step.install?.let { install ->
            val agentsActions = AgentsActions(
                onInstall = actions.install,
                onCancelInstall = actions.cancelInstall,
                onDismissInstall = actions.dismissInstall,
                onSignIn = { command -> onFlow(null); actions.openTerminal(command) },
                onOpenLinux = { onFlow(null); actions.openLinux() },
            )
            // Installed: Start chat (or Sign in, which the agent's chat asks for itself) goes on with the pick.
            InstallSheet(
                row.spec, install, agentsActions,
                onSignInAgent = { onFlow(placedAgentFlow(row, AgentPlace.PHONE, data.explained, actions)) },
                onStartChat = { onFlow(placedAgentFlow(row, AgentPlace.PHONE, data.explained, actions)) },
            )
        }
    }
}
