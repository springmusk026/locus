package dev.locus.feature.chat.voice

/** What a coding agent's [VoiceGate] is. */
internal enum class GateKind {
    /** A permission request: voice can only refuse it ([VoiceAgent.deny]); allowing takes a tap. */
    PERMISSION,

    /** A question (a form or a link): voice can fill in a short answer ([VoiceAgent.fill]); sending takes a tap. */
    QUESTION,
}

/**
 * A coding agent's permission request or question, as voice mode handles it (docs/design/voice-mode.md, "Coding-agent
 * chats"). Unlike an [dev.locus.core.agent.ApprovalRequest] it can't be allowed or answered by voice at all:
 * [VoiceAgent] has [VoiceAgent.deny] and [VoiceAgent.fill] for it and nothing else.
 */
internal data class VoiceGate(
    /** Which request it is; a new key is a new request. */
    val key: String,
    val kind: GateKind,
    /** What voice mode says about it, ready to speak. */
    val prompt: String,
    /** Shown while it waits for a tap on its card. */
    val reason: String,
    /** A question with one choice or one short text: what is said is filled into the card ([VoiceAgent.fill]). */
    val fillable: Boolean = false,
)

/** Why the chat's agent can't take a message now ([VoiceAgentView.blocked]): said, shown, and what helps. */
internal data class VoiceBlock(val reason: String, val fix: VoiceFix = VoiceFix.CHAT)

/**
 * How often voice mode speaks while the agent works, and whether a stop word stops it. The defaults are a Locus chat's;
 * [AGENT] is a coding agent's, whose turns run for minutes.
 */
internal data class VoiceRules(
    /** A changed status is said at most this often. */
    val statusGapMs: Long = VoiceSession.STATUS_GAP_MS,
    /** "Still working" after this long with the same status; null: never. */
    val stillWorkingMs: Long? = null,
    /**
     * A whole utterance that is a stop word stops the turn ([VoiceWords.isStop]), also as a one-word barge-in, and the
     * microphone opens for one short session after each spoken status, where only a stop word counts.
     */
    val stopWords: Boolean = false,
    /** [VoiceAgentView.replyText] is speech already (paths shortened, its tail sentence added): said as it is. */
    val replySpoken: Boolean = false,
) {
    companion object {
        const val AGENT_STATUS_GAP_MS = 45_000L
        const val STILL_WORKING_MS = 120_000L

        val AGENT = VoiceRules(statusGapMs = AGENT_STATUS_GAP_MS, stillWorkingMs = STILL_WORKING_MS, stopWords = true, replySpoken = true)
    }
}

/** What voice may do about [gate]: refuse a permission, fill in a short answer; null: only its card. */
internal fun gatePurpose(gate: VoiceGate): ListenFor? = when {
    gate.kind == GateKind.PERMISSION -> ListenFor.DENY
    gate.fillable -> ListenFor.FILL
    else -> null
}

/** One short session for a gate or a stop word: ending without words isn't "didn't hear anything". */
private val ONE_SHOT = setOf(ListenFor.DENY, ListenFor.FILL, ListenFor.STOP)

/**
 * Nothing to say about it: no speech, or a gate's or a stop word's one short session ending without words (its card
 * waits, or the agent goes on working); a stop word's session that failed isn't worth stopping voice mode for.
 */
internal fun endsQuietly(error: HearError, purpose: ListenFor): Boolean = when (error) {
    HearError.NoSpeech -> true
    HearError.NothingHeard -> purpose in ONE_SHOT
    is HearError.Failed -> purpose == ListenFor.STOP
    else -> false
}

/** An approval or a gate is being handled: its prompt, its microphone, or its card. */
internal val VoicePhase.inApproval: Boolean
    get() = when (this) {
        is VoicePhase.TapApproval, is VoicePhase.TapScreen -> true
        is VoicePhase.Listening -> purpose != ListenFor.MESSAGE && purpose != ListenFor.STOP
        is VoicePhase.Speaking -> kind == SpeechKind.PROMPT
        else -> false
    }

/** Status, waiting, or a microphone nobody has spoken into yet. */
internal val VoicePhase.interruptible: Boolean
    get() = when (this) {
        is VoicePhase.Working, is VoicePhase.Idle -> true
        is VoicePhase.Speaking -> kind == SpeechKind.STATUS || kind == SpeechKind.NOTICE
        is VoicePhase.Listening -> partial.isBlank() && (purpose == ListenFor.MESSAGE || purpose == ListenFor.STOP)
        else -> false
    }

/**
 * Spoken status while the agent works: what it's doing when that changed, at most every [VoiceRules.statusGapMs],
 * and "Still working" after [VoiceRules.stillWorkingMs] of the same (a coding agent's chat).
 */
internal class VoiceStatus(private val rules: VoiceRules, private val words: VoiceWords) {
    private var said: String? = null
    private var at = 0L

    /** A new message: the next status is said at once. */
    fun reset() {
        said = null
        at = 0L
    }

    /** What the agent is doing, in words: the chat's own label, else its running tool's. */
    fun label(v: VoiceAgentView): String? = v.activity ?: v.activeTool?.let(words.activity)

    /** What to say now at time [t], or null for nothing. */
    fun next(v: VoiceAgentView, t: Long): String? {
        val label = label(v)
        val again = rules.stillWorkingMs?.let { label == said && t - at >= it } == true
        val tooSoon = said != null && t - at < rules.statusGapMs
        val quiet = !again && (label == said || tooSoon)
        if (label == null || quiet) return null
        val first = said == null
        said = label
        at = t
        return when {
            again -> words.stillWorking
            first -> words.fill(words.firstStatus, label)
            else -> words.fill(words.status, label)
        }
    }
}
