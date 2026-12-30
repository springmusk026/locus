package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.data.acp.ExternalQueued
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.model.VoiceSettings
import dev.locus.feature.chat.OnFocusAsked
import dev.locus.feature.chat.R
import dev.locus.feature.chat.voice.VoiceAgent
import dev.locus.feature.chat.voice.VoiceExtras
import dev.locus.feature.chat.voice.VoiceMode
import dev.locus.feature.chat.voice.VoiceRules
import dev.locus.feature.chat.voice.hiddenUnderVoice
import dev.locus.feature.chat.voice.rememberVoiceWords
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** Whether voice mode is open over the chat ([open], kept across rotation), and how to open it ([opener]). */
@androidx.compose.runtime.Stable
internal class AgentVoiceOpen(open: androidx.compose.runtime.MutableState<Boolean>, available: Boolean) {
    var open by open

    /** Opens voice mode; null where the phone has no speech recognition. */
    val opener: (() -> Unit)? = if (available) ({ this.open = true }) else null
}

/**
 * Voice mode's open state for a coding agent's chat, as a Locus chat keeps it: only where speech recognition is
 * available, and opened once on arrival when [startVoice] (the Voice shortcut). It closes when the
 * open chat is asked for a message ([focusAsk]), which it would cover.
 */
@Composable
internal fun rememberAgentVoice(startVoice: Boolean, focusAsk: Int = 0): AgentVoiceOpen {
    val context = androidx.compose.ui.platform.LocalContext.current
    val available = remember { android.speech.SpeechRecognizer.isRecognitionAvailable(context) }
    val open = androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var started by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(startVoice, available) {
        if (startVoice && !started) {
            started = true
            open.value = available
        }
    }
    OnFocusAsked(focusAsk) { open.value = false }
    return remember(open, available) { AgentVoiceOpen(open, available) }
}

/**
 * The chat ([content]) with voice mode over it while [voice] is open: the chat out of TalkBack's reach meanwhile
 * ([hiddenUnderVoice]), as in a Locus chat. [agentName] null: the chat isn't looked up yet, so there's nothing to talk to.
 */
@Composable
internal fun AgentVoiceOver(
    voice: AgentVoiceOpen,
    state: ExternalChatState,
    agentName: String?,
    actions: ExternalChatActions,
    /** Settings → Voice; null until they're read, and voice mode waits for them (its speed, listening, status). */
    settings: VoiceSettings?,
    onSend: (String) -> Unit,
    content: @Composable () -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().hiddenUnderVoice(voice.open)) { content() }
        if (voice.open && agentName != null && settings != null) {
            AgentVoiceMode(state, agentName, actions, settings, onSend = onSend, onExit = { voice.open = false })
        }
    }
}

/** Settings → Voice, for voice mode in a coding agent's chat (a Locus chat reads it from its own state). */
@HiltViewModel
class AgentVoiceSettingsViewModel @Inject constructor(settings: SettingsRepository) : ViewModel() {
    /** Null until the settings are read: voice mode doesn't start on defaults the user may have changed. */
    val voice: StateFlow<VoiceSettings?> = settings.settings.map<_, VoiceSettings?> { it.voice }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    private companion object {
        const val STOP_AFTER_MS = 5_000L
    }
}

/**
 * Voice mode over a coding agent's chat (docs/design/voice-mode.md, "Coding-agent chats"): the same voice mode as a
 * Locus chat's, fed by [agentVoiceView]. What is said goes through [onSend], the chat's own send without the box's
 * text or files; the screen shows the first permission, else the first question, else the oldest waiting message, and
 * Stop while the agent works. A permission is allowed and a question's answer sent only by a tap on that card.
 */
@Composable
internal fun AgentVoiceMode(
    state: ExternalChatState,
    agentName: String,
    actions: ExternalChatActions,
    settings: VoiceSettings,
    onSend: (String) -> Unit,
    onExit: () -> Unit,
) {
    val resources = LocalResources.current
    val agentWords = remember(resources) { agentVoiceWords(resources) }
    val base = rememberVoiceWords()
    val words = remember(base, agentWords, agentName) { agentWords.session(base, agentName) }
    val view = remember(state, agentName, agentWords, words) { agentVoiceView(state, agentName, agentWords, words) }
    // What voice filled into a question's card, by question, each fill numbered; the user can still change it.
    var suggested by remember { mutableStateOf<Map<Long, VoiceSuggestion>>(emptyMap()) }
    val current by rememberUpdatedState(state)
    val sendNow by rememberUpdatedState(onSend)
    val agent = remember(actions, agentWords) {
        agentVoiceAgent(state = { current }, actions = actions, onSend = { sendNow(it) }, words = agentWords) { id, fill ->
            suggested = suggested + (id to VoiceSuggestion((suggested[id]?.seq ?: 0) + 1, fill))
        }
    }
    val extras = VoiceExtras(
        agentName = agentName,
        rules = VoiceRules.AGENT,
        words = words,
        onReconnect = actions.onReconnect,
        card = voiceCard(state, agentName, actions, suggested),
        asking = state.permissions.isNotEmpty() || state.questions.isNotEmpty(),
        status = if (state.busy) ({ VoiceStop((state.phase as? ExternalPhase.Working)?.stopping == true, actions.onStop) }) else null,
    )
    VoiceMode(view, settings, agent, blocked = null, onExit = onExit, extras = extras)
}

/**
 * What voice mode may do in a coding agent's chat: send what was said ([onSend]), refuse the permission it names (its
 * "reject once", else cancel), fill a spoken answer into a question's card ([onFilled]) and Stop. There is no allow and
 * no answer: [VoiceAgent.answer] does nothing, and a question's Send is the card's. What a fill says back is the
 * choice's title or the text as speech, credentials as [AgentVoiceWords.secret] and addresses as [AgentVoiceWords.link],
 * as the question's own prompt says its choices; the card gets the real value.
 */
internal fun agentVoiceAgent(
    state: () -> ExternalChatState,
    actions: ExternalChatActions,
    onSend: (String) -> Unit,
    words: AgentVoiceWords = AgentVoiceWords(),
    onFilled: (Long, VoiceFill) -> Unit,
): VoiceAgent = object : VoiceAgent {
    override fun send(text: String) = onSend(text)

    // Nothing here is a Locus approval: a coding agent's permission is never allowed by voice.
    override fun answer(callId: String, approved: Boolean) = Unit

    override fun deny(key: String): Boolean {
        val waiting = permissionOf(state(), key) ?: return false
        actions.onAnswer(waiting.id, denyOption(waiting))
        return true
    }

    override fun fill(key: String, text: String): String? = questionOf(state(), key)?.let { q ->
        voiceFill(q.request, text, words.choices)?.also { onFilled(q.id, it) }?.let { echoLine(words.scrub(it.said), words.link) }
    }

    override fun stop() = actions.onStop()
}

/** The permission request [key] names, while it waits. */
internal fun permissionOf(state: ExternalChatState, key: String): ExternalPermission? = state.permissions.firstOrNull { permissionKey(it) == key }

/** The question [key] names, while it waits. */
internal fun questionOf(state: ExternalChatState, key: String): ExternalQuestion? = state.questions.firstOrNull { questionKey(it) == key && it.waiting }

/** What the voice screen shows of the chat: its first permission, else its first question, else the oldest waiting message. */
private fun voiceCard(
    state: ExternalChatState,
    agentName: String,
    actions: ExternalChatActions,
    suggested: Map<Long, VoiceSuggestion>,
): (@Composable () -> Unit)? {
    val permission = state.permissions.firstOrNull()
    // The one voice reads first (one still waiting), else an opened link's card with its Done.
    val question = state.questions.firstOrNull { it.waiting } ?: state.questions.firstOrNull()
    val waiting = queuedRows(state).filter { it.item.steer == ExternalQueued.Steer.LOCAL }
    return when {
        permission != null -> ({ PermissionCard(permission, agentName, onAnswer = actions.onAnswer) })
        question != null -> ({ ExternalQuestionCard(question, agentName, actions.questions, suggested = suggested[question.id]) })
        waiting.isNotEmpty() -> ({ VoiceWaiting(waiting.first(), waiting.size, agentName, actions.queue.sendNow) })
        else -> null
    }
}

/** The oldest message waiting for the agent, and how many wait, read as one; Send now or Stop & send as on its bubble. */
@Composable
internal fun VoiceWaiting(row: ExternalRow.Queued, count: Int, agentName: String, onSendNow: (String) -> Unit) {
    LocusCard(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.xs)) {
        Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
            Text(pluralStringResource(R.plurals.agent_voice_waiting, count, count, agentName), style = LocusType.cardTitle)
            val words = row.item.text.ifBlank { row.item.attachments.joinToString(", ") { it.name } }
            SupportingText(words, style = LocusType.rowSupporting, maxLines = WAITING_LINES)
        }
        val label = when (row.sendNow) {
            QueuedSendNow.STEER -> R.string.external_queued_send_now
            QueuedSendNow.STOP_AND_SEND -> R.string.external_queued_stop_send
            null -> null
        }
        if (label != null) {
            Row(Modifier.fillMaxWidth().padding(top = Spacing.sm), horizontalArrangement = Arrangement.End) {
                OutlinedButton(onClick = { onSendNow(row.item.id) }) { Text(stringResource(label)) }
            }
        }
    }
}

/** Stop while the agent works, as the composer's; nothing to do while it stops. */
@Composable
internal fun VoiceStop(stopping: Boolean, onStop: () -> Unit) {
    OutlinedButton(onClick = onStop, enabled = !stopping, modifier = Modifier.padding(top = Spacing.lg)) {
        Icon(LocusIcons.Stop, contentDescription = null, modifier = Modifier.size(IconSize.medium))
        Spacer(Modifier.width(Spacing.sm))
        Text(stringResource(R.string.chat_composer_stop))
    }
}

private const val WAITING_LINES = 3
