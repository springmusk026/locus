package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpElicitation
import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.ExternalAgentSession
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.data.acp.SecretLevel
import dev.locus.feature.chat.SpeechPaths
import dev.locus.feature.chat.SpeechText
import dev.locus.feature.chat.SpeechWords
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
 * What refusing [permission] by voice answers: the agent's "reject once", Locus's own Deny only for Locus's own question
 * ([ExternalPermission.fromLocus]), or null, which cancels the request, when there's neither. Never an id that another
 * option shares unless that one rejects once too: answering "reject always" or an allow by voice must be impossible
 * even when an agent gives two options one id (#833).
 */
internal fun denyOption(permission: ExternalPermission): String? {
    val options = permission.options
    fun once(id: String) = options.filter { it.id == id }.all { it.kind == AcpOptionKind.REJECT_ONCE || (it.kind == null && permission.fromLocus) }
    return options.firstOrNull { it.kind == AcpOptionKind.REJECT_ONCE && once(it.id) }?.id
        ?: options.firstOrNull { permission.fromLocus && it.id == ExternalAgentSession.REJECT && once(it.id) }?.id
}

/** "Claude Code asks to run: npm test. To refuse, say no. Allowing needs a tap on the screen." Credentials aren't said. */
internal fun permissionPrompt(permission: ExternalPermission, agentName: String, words: AgentVoiceWords = AgentVoiceWords(), link: String = SpeechText.LINK): String {
    val what = spokenLine(words.scrub(permission.call.title), link = link)
    val template = if (permission.fromLocus) words.locusAsks else words.asks(permission.call.kind)
    val asks = words.fill(template, agentName, what).trim().trimEnd(':', '.')
    return "$asks. ${words.permissionTail}"
}

/**
 * The question and its choices, and what voice can do about it: fill in the one choice or short text (Send stays a
 * tap), or only point at the card. A link's address isn't read, and a question for a password, token or key, or one that
 * may be and would take a spoken text ([voiceSecret]), is announced without its words.
 */
private fun questionGate(question: ExternalQuestion, agentName: String, words: AgentVoiceWords, voice: VoiceWords): VoiceGate {
    val request = question.request
    val link = voice.speech.link
    val message = spokenLine(words.scrub(request.message.ifBlank { request.title.orEmpty() }), cap = false, link = link)
    val asks = if (message.isBlank()) agentName else words.fill(words.questionAsks, agentName, message)
    val fillable = voiceFillable(request)
    val prompt = when {
        request.mode == AcpElicitation.Mode.URL -> words.fill(words.linkAsks, agentName)
        voiceSecret(request) == SecretLevel.CERTAIN -> words.fill(words.secretAsks, agentName)
        voiceSecret(request) == SecretLevel.MAYBE -> words.fill(words.maybeSecretAsks, agentName)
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
    val line = SpeechPaths.forSpeech(SpeechText.prepare(text, SpeechWords(link = link)), link).replace('\n', ' ').replace(SPACES, " ").trim().trimEnd('.')
    if (!cap || line.length <= MAX_LINE) return line
    return line.take(MAX_LINE).substringBeforeLast(' ').trimEnd(',', ';', ':') + "…"
}

/** What voice says it filled in: as it is (no Markdown reading: "> 1 GB" stays), addresses as [link], paths as file names. */
internal fun echoLine(text: String, link: String): String = SpeechPaths.forSpeech(text, link).replace(SPACES, " ").trim()

private fun sentence(text: String): String = if (text.lastOrNull() in SENTENCE_ENDS) text else "$text."

private const val PERMISSION = "permission:"
private const val QUESTION = "question:"

/** About the longest a permission's title is said; the card shows all of it. */
private const val MAX_LINE = 140
private val SPACES = Regex("\\s+")
private val SENTENCE_ENDS = setOf('.', '?', '!', '…', '。', '？', '！', '؟')
