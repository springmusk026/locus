package dev.locus.feature.chat.voice

import dev.locus.core.agent.ApprovalRequest

/**
 * An approval in [VoiceSession] (docs/design/voice-mode.md, "Approvals by voice"): it is said, then "allow" and "confirm"
 * or a no answers it, when [VoiceApprovals] lets voice answer it at all; otherwise it waits for a tap.
 */
internal class VoiceApprovalFlow(
    private val io: VoiceDevices,
    private val agent: VoiceAgent,
    private val words: VoiceWords,
    /** The chat as voice mode last saw it. */
    private val view: () -> VoiceAgentView,
    private val next: () -> Unit,
    private val listen: (ListenFor) -> Unit,
) {
    /** The approval being handled, and whether "allow" was heard for it. */
    var key: String? = null
    var confirming = false

    /** Unclear answers so far. */
    private var misses = 0

    val step: ListenFor get() = if (confirming) ListenFor.CONFIRM else ListenFor.APPROVAL

    /** It was answered elsewhere, or its prompt was cut off: it is asked again from the start if it still waits. */
    fun drop() {
        key = null
        confirming = false
    }

    fun answer(text: String, confirmStep: Boolean) {
        val request = view().approval?.takeIf { it.key == key }
        // Answered on screen meanwhile, or no longer one voice may answer.
        if (request == null || !VoiceApprovals.voiceAllowed(request, words)) return next()
        when (VoiceApprovals.parse(text, confirmStep, words.answers)) {
            VoiceReply.DENY -> {
                agent.answer(request.key, false)
                key = null
                confirming = false
                io.speak(words.denied, SpeechKind.NOTICE) { next() }
            }
            VoiceReply.ALLOW -> if (!confirmStep) {
                confirming = true
                misses = 0
                io.speak(words.confirmPrompt, SpeechKind.PROMPT) { listen(ListenFor.CONFIRM) }
            } else unclear()
            VoiceReply.CONFIRM -> if (confirmStep) {
                agent.answer(request.key, true)
                key = null
                confirming = false
                io.speak(words.allowed, SpeechKind.NOTICE) { next() }
            } else unclear()
            VoiceReply.UNCLEAR -> unclear()
        }
    }

    fun unclear() {
        val request = view().approval?.takeIf { it.key == key } ?: return next()
        misses++
        if (misses >= VoiceSession.MAX_UNCLEAR) {
            confirming = false
            io.speak(words.unclearTap, SpeechKind.PROMPT) { io.phaseState.value = VoicePhase.TapApproval(request, words.notClear) }
            return
        }
        val step = if (confirming) ListenFor.CONFIRM else ListenFor.APPROVAL
        io.speak(if (confirming) words.unclearConfirm else words.unclearAgain, SpeechKind.PROMPT) { listen(step) }
    }

    fun start(request: ApprovalRequest) {
        key = request.key
        confirming = false
        misses = 0
        val reason = VoiceApprovals.tapReason(request, words)
        if (reason != null) {
            io.speak(VoiceApprovals.tapPrompt(request, reason, words), SpeechKind.PROMPT) { io.phaseState.value = VoicePhase.TapApproval(request, reason) }
        } else {
            io.speak(VoiceApprovals.askPrompt(request, words), SpeechKind.PROMPT) { listen(ListenFor.APPROVAL) }
        }
    }
}
