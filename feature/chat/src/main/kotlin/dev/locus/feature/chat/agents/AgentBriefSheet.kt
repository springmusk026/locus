package dev.locus.feature.chat.agents

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.AgentBrief
import dev.locus.core.data.acp.ExternalAgentSession
import dev.locus.core.data.acp.ExternalAgents
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.WorkingStatusLine
import dev.locus.feature.chat.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What the brief sheet does: reads the text as it stands, and lets the agent have the project's instructions or not. */
internal class BriefActions(val onShow: () -> Unit = {}, val onInstructions: (Boolean) -> Unit = {})

/** What [chatId]'s agent is told when it next starts, read when its sheet opens (docs/design/external-agents.md, "What an agent is told"). */
internal class ChatBrief(
    private val chatId: String,
    private val external: ExternalAgents,
    private val conversations: ConversationRepository,
    private val session: StateFlow<ExternalAgentSession?>,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow<AgentBrief?>(null)
    val state: StateFlow<AgentBrief?> = _state.asStateFlow()

    val actions = BriefActions(onShow = { scope.launch { read() } }, onInstructions = { on -> scope.launch { set(on) } })

    private suspend fun read() {
        val s = session.value ?: return
        _state.value = external.briefs.of(s.spec.id, s.where is ExternalWhere.Phone, conversations.get(chatId)?.projectId)
    }

    private suspend fun set(on: Boolean) {
        val agent = session.value?.spec?.id ?: return
        val project = conversations.get(chatId)?.projectId ?: return
        external.briefs.setInstructions(project, agent, on)
        read()
    }
}

/** The exact text [agent] gets on top of its own prompt, and the switch for the project's instructions in it; [brief] null while it's read. */
@Composable
internal fun AgentBriefSheet(agent: String, brief: AgentBrief?, refused: Boolean, actions: BriefActions, onDismiss: () -> Unit) {
    LaunchedEffect(Unit) { actions.onShow() }
    LocusSheet(title = stringResource(R.string.external_brief_title, agent), onDismiss = onDismiss) {
        Says(stringResource(R.string.external_brief_about, agent))
        if (brief == null) {
            WorkingStatusLine(stringResource(R.string.external_brief_reading))
            return@LocusSheet
        }
        if (refused) Banner(stringResource(R.string.external_brief_refused, agent), Tone.Caution)
        InstructionsSwitch(agent, brief, actions.onInstructions)
        SectionLabel(stringResource(R.string.external_brief_text))
        CommandBlock(brief.text, wrap = true)
        SupportingText(stringResource(R.string.external_brief_when, agent))
    }
}

@Composable
private fun InstructionsSwitch(agent: String, brief: AgentBrief, onChange: (Boolean) -> Unit) {
    val project = brief.projectName ?: return
    if (brief.instructions == AgentBrief.Instructions.NONE) return Says(stringResource(R.string.external_brief_no_instructions, project))
    JoinedList {
        piece {
            SwitchRow(
                title = stringResource(R.string.external_brief_switch),
                checked = brief.instructions != AgentBrief.Instructions.OFF,
                onCheckedChange = onChange,
                subtitle = stringResource(R.string.external_brief_switch_body, project, agent),
                error = if (brief.instructions == AgentBrief.Instructions.UNCHECKED) stringResource(R.string.external_brief_unchecked) else null,
            )
        }
    }
}
