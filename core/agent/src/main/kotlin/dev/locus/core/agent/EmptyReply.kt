package dev.locus.core.agent

import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.LlmErrorText
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.StopReason

/**
 * A reply with no answer (#494): no text (or only whitespace) and no calls. Qwen-style servers can put a whole
 * reply in `reasoning_content` and end with `finish_reason: "stop"`; stored as a finished turn, it ended the task
 * with nothing said, and after its reasoning was stripped it went to the provider as an empty assistant message,
 * which strict providers refuse on every later request. [AgentLoop] keeps such a reply for its reasoning only,
 * asks once more, and on a second one ends the run with [failed].
 *
 * A refusal says why on its own ([Outcome.Refused]), and a paused turn (Anthropic `pause_turn`) continues, so
 * neither is one. Nor is a reply with [pictures] and no words, shown or not (docs/design/reply-pictures.md): asked
 * again, it would be paid for twice.
 */
internal object EmptyReply {
    fun of(turn: AssistantTurn, pictures: Boolean = false): Boolean =
        !pictures && turn.toolCalls.isEmpty() && turn.text.isBlank() && turn.stopReason != StopReason.REFUSAL && turn.stopReason != StopReason.PAUSE_TURN

    /**
     * How the run ends after two empty replies from the model labelled [label]: "returned only its reasoning" when
     * it showed some ([reasoned]), else "an empty reply". As data ([LlmErrorText]), so the chat says it in the
     * user's language, with Try again and the usual advice for a failure that repeats.
     */
    fun failed(reasoned: Boolean, label: String, servedBy: Pair<String?, String?>): Outcome.Failed {
        val text = LlmErrorText(if (reasoned) LlmErrorText.Kind.REASONING_ONLY else LlmErrorText.Kind.EMPTY_REPLY, listOf(label))
        return Outcome.Failed(text.english, LlmException(text.english, text = text), servedBy.first, servedBy.second)
    }

    /** A reply cut off by the output limit with nothing to show: not asked again, since the same request would hit it again. */
    fun cutOff(label: String, servedBy: Pair<String?, String?>): Outcome.Failed {
        val text = LlmErrorText(LlmErrorText.Kind.OUTPUT_LIMIT_NO_ANSWER, listOf(label))
        return Outcome.Failed(text.english, LlmException(text.english, text = text), servedBy.first, servedBy.second)
    }
}
