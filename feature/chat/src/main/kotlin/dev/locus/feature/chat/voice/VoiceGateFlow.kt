package dev.locus.feature.chat.voice

/**
 * A coding agent's permission requests and questions in [VoiceSession] (docs/design/voice-mode.md, "Coding-agent
 * chats"): a [VoiceGate] is said, then voice listens once for a no ([VoiceAgent.deny]) or for an answer to fill in
 * ([VoiceAgent.fill]), and otherwise waits on its card ([VoicePhase.TapScreen]). Nothing here allows or sends.
 */
internal class VoiceGateFlow(
    private val io: VoiceDevices,
    private val agent: VoiceAgent,
    private val words: VoiceWords,
    /** The chat as voice mode last saw it. */
    private val view: () -> VoiceAgentView,
    /** [VoiceSession]'s own: what to do when nothing is in progress, and listening (never while the agent is blocked). */
    private val next: () -> Unit,
    private val listen: (ListenFor) -> Unit,
) {
    /** The gate whose prompt was said: while it waits, it is asked only once. */
    var key: String? = null

    /**
     * The gate whose prompt was said went (answered on its card, the turn ended): its prompt or microphone stops and
     * voice mode goes on. A new one interrupts status and an idle microphone, as an approval does, never someone talking.
     */
    fun changed(v: VoiceAgentView): Boolean {
        val gate = v.gate
        val gone = key != null && gate?.key != key
        if (gone) key = null
        val arrived = gate != null && gate.key != key
        val interrupt = (gone && io.phaseNow.inApproval) || (arrived && io.phaseNow.interruptible)
        if (interrupt) {
            io.silence()
            next()
        }
        return interrupt
    }

    /** Says what the gate asks, then listens once for a no or for the answer to fill in, or shows its card. */
    fun start(gate: VoiceGate) {
        key = gate.key
        val purpose = gatePurpose(gate)
        io.speak(gate.prompt, SpeechKind.PROMPT, ear = purpose != null) { if (purpose != null) listen(purpose) else tapScreen() }
    }

    /** The gate waits for a touch on its card, the microphone off; gone meanwhile, voice mode goes on. */
    fun tapScreen() {
        io.silence()
        val gate = view().gate?.takeIf { it.key == key }
        if (gate == null) next() else io.phaseState.value = VoicePhase.TapScreen(gate.reason)
    }

    /** A clear no refuses the permission; anything else, "yes" and "allow" included, leaves its card waiting. */
    fun deny(text: String) {
        val gate = view().gate?.takeIf { it.key == key && it.kind == GateKind.PERMISSION }
        // A no, or a stop word in the app's language or English ("para", "cancel").
        val refuses = VoiceApprovals.parse(text, false, words.answers) == VoiceReply.DENY || words.isStop(text, polite = true)
        when {
            gate == null || !refuses -> tapScreen()
            // "Denied." only when a request was waiting; answered on its card meanwhile, voice mode just goes on.
            agent.deny(gate.key) -> io.speak(words.denied, SpeechKind.NOTICE) { next() }
            else -> next()
        }
    }

    /** What was said goes into the question's card, said back; Send stays a tap. */
    fun fill(text: String) {
        val gate = view().gate?.takeIf { it.key == key && it.kind == GateKind.QUESTION && it.fillable }
        val filled = gate?.let { agent.fill(it.key, text) }
        when {
            gate == null -> tapScreen()
            filled == null -> io.speak(words.fillMissed, SpeechKind.NOTICE) { tapScreen() }
            else -> io.speak(words.fill(words.filled, filled), SpeechKind.NOTICE) { tapScreen() }
        }
    }

    fun stopTurn() {
        agent.stop()
        io.phaseState.value = VoicePhase.Working(words.stopping)
    }
}
