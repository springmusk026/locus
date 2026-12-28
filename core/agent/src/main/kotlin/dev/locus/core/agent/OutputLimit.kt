package dev.locus.core.agent

/**
 * Replies the model didn't finish (#524, docs/design/provider-failures.md, "Unfinished replies"): an answer cut off by
 * the output limit (Anthropic `stop_reason: "max_tokens"`, Chat Completions `finish_reason: "length"`, Responses
 * `incomplete_details.reason: "max_output_tokens"`), or a turn Anthropic paused (`stop_reason: "pause_turn"`) because
 * its server-side tool loop reached its iteration limit. Neither is the task's answer.
 *
 * - A cut-off answer is kept, and Locus asks the model to go on from where it stopped ([NOTE]), up to [CONTINUES]
 *   times in a row. Not one of pictures alone ([pictureOnly]).
 * - A paused turn is sent back as it is, with no message after it, as Anthropic's docs say to continue one, up to
 *   [PAUSE_ROUNDS] times in a row.
 *
 * Past either, the run ends with [Outcome.CutOff]: the chat says the reply isn't complete, and a helper's report is
 * marked partial. A reply cut off in the middle of a tool call is [ToolLoopGuard]'s ([ToolLoopGuard.OUTPUT_LIMIT_STEPS]).
 */
object OutputLimit {
    /**
     * Whether [turn], a reply without calls, is unfinished in a way this handles: a paused turn, or an answer cut off
     * by a provider's output limit. An on-device engine's cut-off isn't: it stops decoding for critical heat (its note
     * says to wait for the phone to cool) and at Light mode's length cap, and going on would undo both. Those replies
     * end as they are.
     */
    fun unfinished(turn: dev.locus.core.llm.AssistantTurn): Boolean =
        turn.stopReason == dev.locus.core.llm.StopReason.PAUSE_TURN ||
            (turn.stopReason == dev.locus.core.llm.StopReason.MAX_TOKENS && turn.format != dev.locus.core.model.ApiFormat.ON_DEVICE)

    /**
     * Whether a cut-off reply was [pictures] and no words: there is no sentence to go on with, and "continue" would draw,
     * and be paid for, again (docs/design/reply-pictures.md). The run ends with [Outcome.CutOff].
     */
    fun pictureOnly(turn: dev.locus.core.llm.AssistantTurn, pictures: dev.locus.core.model.Part.ReplyPictures?): Boolean =
        pictures != null && turn.text.isBlank() && turn.stopReason == dev.locus.core.llm.StopReason.MAX_TOKENS

    /** Automatic "go on" requests after an answer cut off by the output limit, in a row. */
    const val CONTINUES = 2

    /** Paused turns sent back, in a row. */
    const val PAUSE_ROUNDS = 3

    /** Locus's note after a cut-off answer: the model goes on from there without starting over. */
    const val NOTE = "Your last reply was cut off by the output limit before it ended. Continue exactly where it stopped, " +
        "mid-sentence or mid-code-block if that's where it was: don't repeat what you already wrote, don't apologise and " +
        "don't summarise. If a lot is left, finish it in smaller pieces."

    /** The note when it was cut off inside a tool call that couldn't be kept ([dev.locus.core.llm.AssistantTurn.callCutOff]). */
    const val CALL_NOTE = "Your last reply hit the output limit in the middle of a tool call, so that call was not run and isn't shown. " +
        "Make it again with smaller arguments, e.g. write the file in parts."
}
