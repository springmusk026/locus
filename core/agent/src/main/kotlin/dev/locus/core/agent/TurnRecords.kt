package dev.locus.core.agent

import dev.locus.core.llm.AssistantTurn
import dev.locus.core.model.Part

/**
 * The hidden records a stored reply carries for the adapters, so later requests of the chat are rebuilt the way this
 * one was sent (none is shown or sent as content):
 * - what effort the turn was asked for, for adapters that change it mid-chat per message;
 * - where the request put the system prompt, for the Responses adapter on GPT-6.2 and later;
 * - whether the chat sends the strict content shape, for the Chat Completions adapter;
 * - the deferred tools a search returned, as the request sent them (core/llm `FrozenTools`);
 * - whether the request asked a model that thinks only when asked (core/llm `ChosenThinking`);
 * - a recovery from thinking blocks bound to another prefix (core/llm `ThinkingBinding`).
 *
 * An unanswered reply keeps only the strict content shape and the thinking recovery, which say how the chat is sent
 * from now on; the others describe a turn adapters send, and an unanswered one isn't.
 */
internal object TurnRecords {
    fun of(turn: AssistantTurn, unanswered: Boolean): List<Part> {
        val strict = Part.StrictContent.takeIf { turn.strictContent }
        return if (unanswered) {
            listOfNotNull(strict, turn.thinkingDropped)
        } else {
            listOfNotNull(turn.turnEffort, Part.SystemInInput.takeIf { turn.systemInInput }, strict, turn.foundTools, turn.turnThinking, turn.thinkingDropped)
        }
    }
}
