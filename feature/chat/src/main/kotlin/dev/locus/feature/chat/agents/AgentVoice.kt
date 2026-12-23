package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpToolContent
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalFailure
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalProblem
import dev.locus.feature.chat.SpeechPaths
import dev.locus.feature.chat.SpeechText
import dev.locus.feature.chat.SpeechWords
import dev.locus.feature.chat.voice.VoiceAgentView
import dev.locus.feature.chat.voice.VoiceBlock
import dev.locus.feature.chat.voice.VoiceFix
import dev.locus.feature.chat.voice.VoiceWords

/**
 * A coding agent's chat as voice mode needs it (docs/design/voice-mode.md, "Coding-agent chats"), as [voiceView][dev.locus.feature.chat.voice.voiceView]
 * is for a Locus chat. The reply is the agent's last message, as speech; status comes from the running tool's kind;
 * a permission or a question is a [dev.locus.feature.chat.voice.VoiceGate], never an approval. Pure, so it is tested.
 */
internal fun agentVoiceView(
    state: ExternalChatState,
    agentName: String,
    words: AgentVoiceWords = AgentVoiceWords(),
    voice: VoiceWords = VoiceWords(),
): VoiceAgentView {
    val items = state.transcript.items
    val at = items.indexOfLast { it is ExternalItem.Agent }
    val reply = items.getOrNull(at) as ExternalItem.Agent?
    return VoiceAgentView(
        // A message waiting for the agent to start runs too: it goes once the agent is ready. A turn the connection dropped
        // in runs until reconnecting ends: voice neither says it finished nor listens meanwhile.
        running = state.working || state.queued != null || (state.reconnecting && state.cutOff != null),
        replyKey = reply?.key,
        replyText = reply?.let { replySpeech(it.text, turnAround(items, at), words, voice.speech) },
        activity = activity(state, agentName, words, voice),
        turn = (state.phase as? ExternalPhase.Working)?.since,
        turnBaseline = items.subList(0, items.indexOfLast { it is ExternalItem.User }.coerceAtLeast(0)).lastOrNull { it is ExternalItem.Agent }?.key,
        ending = ending(state, agentName, words, voice.speech.link),
        gate = agentGate(state, agentName, words, voice),
        blocked = agentBlock(state.phase, agentName, words),
    )
}

/** The reply as said, then one sentence about what's only on the screen: the files the turn changed, or its code. */
internal fun replySpeech(markdown: String, turn: List<ExternalItem>, words: AgentVoiceWords, speech: SpeechWords = SpeechWords()): String {
    val spoken = SpeechText.forAgentVoice(words.scrub(markdown), speech = speech)
    val changed = editedFiles(turn).size
    val tail = when {
        changed > 0 -> words.changedFiles(changed)
        spoken.dropped && !spoken.empty && !spoken.cut -> words.codeOnScreen
        else -> null
    }
    return listOfNotNull(spoken.text, tail).joinToString(" ")
}

/** What the agent is doing: starting, stopping, or its running tool's kind (never the tool's title or arguments). */
private fun activity(state: ExternalChatState, agentName: String, words: AgentVoiceWords, voice: VoiceWords): String? =
    when (val phase = state.phase) {
        is ExternalPhase.Connecting -> words.fill(if (state.reconnecting) words.reconnecting else words.starting, agentName)
        is ExternalPhase.Working -> if (phase.stopping) voice.stopping else if (state.away) words.fill(words.reconnecting, agentName) else runningTool(state)?.let { kind ->
            words.activity(kind, editedFiles(currentTurn(state.transcript.items)).size)
        }
        else -> null
    }

private fun runningTool(state: ExternalChatState): AcpToolKind? =
    currentTurn(state.transcript.items).lastOrNull { it is ExternalItem.Tool && it.call.status.running }?.let { (it as ExternalItem.Tool).call.kind }

/** The files [turn]'s edits touch (not counting ones that failed), each once. */
internal fun editedFiles(turn: List<ExternalItem>): Set<String> = turn.asSequence()
    .filterIsInstance<ExternalItem.Tool>()
    .map { it.call }
    .filter { it.kind == AcpToolKind.EDIT && it.status != AcpToolStatus.FAILED }
    .flatMap { call -> call.content.filterIsInstance<AcpToolContent.Diff>().map { it.path } + call.locations.map { it.path } }
    .toSet()

/** The items after the last message the user sent: the turn going on. */
private fun currentTurn(items: List<ExternalItem>): List<ExternalItem> = items.drop(items.indexOfLast { it is ExternalItem.User } + 1)

/** The turn item [at] belongs to: from after the user's message before it to the next one. */
private fun turnAround(items: List<ExternalItem>, at: Int): List<ExternalItem> {
    val start = items.subList(0, at).indexOfLast { it is ExternalItem.User } + 1
    val next = items.drop(at).indexOfFirst { it is ExternalItem.User }
    return items.subList(start, if (next < 0) items.size else at + next)
}

/** How the last turn ended when not with a reply: the notice that closes it. */
private fun ending(state: ExternalChatState, agentName: String, words: AgentVoiceWords, link: String): String? {
    val last = state.transcript.items.lastOrNull() as? ExternalItem.Notice
    // A turn the connection dropped in, once reconnecting ended (back, or given up): check before sending it again.
    if (state.cutOff != null && !state.reconnecting) return words.dropped
    return when (last?.kind) {
        ExternalItem.Notice.Kind.STOPPED -> if (state.queueHeld && state.queue.isNotEmpty()) words.stoppedHeld else words.stopped
        ExternalItem.Notice.Kind.REFUSED -> words.fill(words.refused, agentName)
        ExternalItem.Notice.Kind.LIMIT -> words.fill(words.limit, agentName)
        ExternalItem.Notice.Kind.FAILED -> {
            val message = ExternalFailure.readable(state.failed?.message ?: last.detail.orEmpty())
            if (message.isBlank()) words.fill(words.failedPlain, agentName) else words.fill(words.failed, agentName, SpeechPaths.forSpeech(SpeechText.prepare(words.scrub(message)), link))
        }
        else -> null
    }
}

/**
 * Why the agent can't take a message: not signed in, or stopped with a problem. An agent that is starting, or offline
 * without one (it starts with the next message), isn't blocked.
 */
internal fun agentBlock(phase: ExternalPhase, agentName: String, words: AgentVoiceWords = AgentVoiceWords()): VoiceBlock? = when (phase) {
    is ExternalPhase.SignIn -> VoiceBlock(words.fill(words.signIn, agentName), VoiceFix.CHAT)
    is ExternalPhase.Offline -> phase.problem?.let { problemBlock(it, agentName, words) }
    else -> null
}

private fun problemBlock(problem: ExternalProblem, agentName: String, words: AgentVoiceWords): VoiceBlock {
    val (template, fix) = when (problem) {
        is ExternalProblem.LinuxMissing -> words.linuxMissing to VoiceFix.CHAT
        is ExternalProblem.NotInstalled -> words.notInstalled to VoiceFix.CHAT
        is ExternalProblem.BadSystemCall -> words.badSystemCall to VoiceFix.CHAT
        is ExternalProblem.Version -> words.version to VoiceFix.CHAT
        is ExternalProblem.Exited -> words.ended to VoiceFix.RECONNECT
        is ExternalProblem.Timeout -> words.timedOut to VoiceFix.RECONNECT
        is ExternalProblem.SshFailed -> words.sshFailed to VoiceFix.RECONNECT
        ExternalProblem.SshDropped -> words.sshDropped to VoiceFix.RECONNECT
        is ExternalProblem.SshAway -> words.sshAway to VoiceFix.RECONNECT
        is ExternalProblem.Failed -> words.stoppedWithError to VoiceFix.RECONNECT
    }
    return VoiceBlock(words.fill(template, agentName), fix)
}
