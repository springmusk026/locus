package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role

/**
 * Thinking on the Claude models that don't think unless asked (#895). For [MODELS], no `thinking` means off and
 * `adaptive` turns it on, whatever the effort (the table "Thinking types by model",
 * platform.claude.com/docs/en/build-with-claude/thinking/reference/configuration, read 2026-12-23), so a request asks
 * for it when the user picked a level ([ChatRequest.think]).
 *
 * The type is part of the cached prompt: "`thinking.type` … Messages: Miss", tools and system too on some models
 * (…/thinking/reference/context-and-caching, read 2026-12-23). So a chat keeps what it started with. Each reply of
 * these models records whether its request asked ([Part.TurnThinking]), and [on] reads only the request's messages:
 *
 * - No reply of this model yet (a new chat, one just summarised or moved to this model): the user's pick. There is no
 *   cached conversation to lose.
 * - The model's last reply has no record: the chat is from before this. Off, as always, and still not recorded.
 * - It has one: the user's pick, so a level picked or cleared later counts, at the one cache miss a new level costs
 *   there anyway. Not between a call and its result, where a turn must keep its setting (…/reference/tool-use,
 *   "Changes during a turn"), and not for a request with no pick of its own (a summary, a side question, a fork): these
 *   send what the chat last sent, and so read its cache.
 */
internal object ChosenThinking {
    val MODELS = setOf("claude-opus-4-8", "claude-opus-4-7", "claude-opus-4-6", "claude-sonnet-4-6")

    /** The [MODELS] on Bedrock's Messages endpoint that Locus uses for them (…/claude-in-amazon-bedrock, read 2026-12-23). */
    val BEDROCK_MODELS = setOf("claude-opus-4-8", "claude-opus-4-7")

    /** A 400 about the request's own `thinking` field, not about a thinking block in `messages` (`messages.1.content.0.thinking…`). */
    private val REFUSED = Regex("""(?<![.\w`])thinking[.:]|adaptive thinking is not supported""")

    /** Whether [request] to [model] (the wire id) asks for thinking; [level]: it also sends the picked level. */
    fun on(request: ChatRequest, model: String, level: Boolean): Boolean {
        val pick = request.think?.let { it && level }
        val last = lastReply(request.messages, model) ?: return pick == true
        val before = record(last)?.on
        val inCall = request.messages.takeLastWhile { it.role != Role.ASSISTANT }.any { it.toolResults.isNotEmpty() }
        return if (before == null || inCall) before == true else pick ?: before
    }

    /** What the reply to a request that asked ([on]) or didn't records; null in a chat from before this, which stays as it is. */
    fun record(messages: List<Message>, model: String, on: Boolean): Part.TurnThinking? =
        Part.TurnThinking(model, on).takeIf { lastReply(messages, model).let { it == null || record(it) != null } }

    fun refuses(body: String): Boolean = REFUSED.containsMatchIn(body.lowercase())

    /** [model]'s last reply. One that doesn't say which model wrote it counts as this one's. */
    private fun lastReply(messages: List<Message>, model: String): Message? = messages.lastOrNull { m ->
        m.role == Role.ASSISTANT && m.format == ApiFormat.ANTHROPIC_MESSAGES && (record(m)?.model ?: m.reply?.model?.trim() ?: model) == model
    }

    private fun record(m: Message): Part.TurnThinking? = m.parts.firstNotNullOfOrNull { it as? Part.TurnThinking }
}
