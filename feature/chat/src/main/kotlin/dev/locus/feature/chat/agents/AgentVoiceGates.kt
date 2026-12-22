package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitation
import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.ExternalAgentSession
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.feature.chat.SpeechPaths
import dev.locus.feature.chat.SpeechText
import dev.locus.feature.chat.voice.GateKind
import dev.locus.feature.chat.voice.VoiceGate
import dev.locus.feature.chat.voice.VoiceWords

/*
 * A coding agent's permission requests and questions in voice mode (docs/design/voice-mode.md, "Coding-agent chats"):
 * what is said about them, and the one thing voice may do to a permission, refuse it. Allowing one, or sending an
 * answer, has no voice path at all: they're [VoiceGate]s, which VoiceAgent can only deny or fill.
 */

/** The first permission request, else the first question waiting: what voice mode says about it now. */
internal fun agentGate(state: ExternalChatState, agentName: String, words: AgentVoiceWords = AgentVoiceWords(), voice: VoiceWords = VoiceWords()): VoiceGate? =
    state.permissions.firstOrNull()?.let { VoiceGate(permissionKey(it), GateKind.PERMISSION, permissionPrompt(it, agentName, words, voice.speech.link), words.permissionReason) }
        ?: state.questions.firstOrNull { it.waiting }?.let { questionGate(it, agentName, words, voice) }

internal fun permissionKey(permission: ExternalPermission): String = PERMISSION + permission.id

internal fun questionKey(question: ExternalQuestion): String = QUESTION + question.id

/**
 * What refusing [permission] by voice answers: the agent's "reject once" (never "reject always"), Locus's own Deny for
 * its settings question, or null, which cancels the request, when the agent offers neither.
 */
internal fun denyOption(permission: ExternalPermission): String? =
    permission.options.firstOrNull { it.kind == AcpOptionKind.REJECT_ONCE }?.id
        ?: permission.options.firstOrNull { it.id == ExternalAgentSession.REJECT }?.id

/** "Claude Code asks to run: npm test. To refuse, say no. Allowing needs a tap on the screen." Credentials aren't said. */
internal fun permissionPrompt(permission: ExternalPermission, agentName: String, words: AgentVoiceWords = AgentVoiceWords(), link: String = SpeechText.LINK): String {
    val what = spokenLine(words.scrub(permission.call.title), link = link)
    val template = if (permission.fromLocus) words.locusAsks else words.asks(permission.call.kind)
    val asks = words.fill(template, agentName, what).trim().trimEnd(':', '.')
    return "$asks. ${words.permissionTail}"
}

/**
 * The question and its choices, and what voice can do about it: fill in the one choice or short text (Send stays a
 * tap), or only point at the card. A link's address isn't read, and a password, token or key is never asked aloud.
 */
private fun questionGate(question: ExternalQuestion, agentName: String, words: AgentVoiceWords, voice: VoiceWords): VoiceGate {
    val request = question.request
    val link = voice.speech.link
    val message = spokenLine(words.scrub(request.message.ifBlank { request.title.orEmpty() }), cap = false, link = link)
    val asks = if (message.isBlank()) agentName else words.fill(words.questionAsks, agentName, message)
    val fillable = voiceFillable(request)
    val prompt = when {
        request.mode == AcpElicitation.Mode.URL -> words.fill(words.linkAsks, agentName)
        request.secret || request.fields.any { it is AcpElicitField.Text && it.secret } -> words.fill(words.secretAsks, agentName)
        fillable -> listOfNotNull(sentence(asks), choicesLine(request, words, voice), words.questionSay).joinToString(" ")
        else -> "${sentence(asks)} ${words.questionTap}"
    }
    return VoiceGate(questionKey(question), GateKind.QUESTION, prompt, if (fillable) words.fillReason else words.tapReason, fillable)
}

/** "You can say PostgreSQL, or SQLite." for the choice voice fills in; null for a text answer. */
private fun choicesLine(request: AcpElicitation, words: AgentVoiceWords, voice: VoiceWords): String? {
    val options = voiceFillFields(request)?.first?.options?.map { spokenLine(words.scrub(it.title), cap = false, link = voice.speech.link) }?.filter { it.isNotBlank() }
    if (options.isNullOrEmpty()) return null
    val list = if (options.size == 1) options.single() else voice.fill(voice.listLast, options.dropLast(1).reduce { a, b -> voice.fill(voice.listJoin, a, b) }, options.last())
    return voice.fill(voice.youCanSay, "", list).trim()
}

/** [text] as one spoken line: Markdown out, addresses as [link], paths as file names; [cap]: about [MAX_LINE] characters. */
internal fun spokenLine(text: String, cap: Boolean = true, link: String = SpeechText.LINK): String {
    val line = SpeechPaths.forSpeech(SpeechText.prepare(text), link).replace('\n', ' ').replace(SPACES, " ").trim().trimEnd('.')
    if (!cap || line.length <= MAX_LINE) return line
    return line.take(MAX_LINE).substringBeforeLast(' ').trimEnd(',', ';', ':') + "…"
}

private fun sentence(text: String): String = if (text.lastOrNull() in SENTENCE_ENDS) text else "$text."

private const val PERMISSION = "permission:"
private const val QUESTION = "question:"

/** About the longest a permission's title is said; the card shows all of it. */
private const val MAX_LINE = 140
private val SPACES = Regex("\\s+")
private val SENTENCE_ENDS = setOf('.', '?', '!', '…', '。', '？', '！')
