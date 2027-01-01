package dev.locus.core.agent

import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.AudioInput
import dev.locus.core.llm.ChatRequest
import dev.locus.core.model.TokenUsage

/**
 * Tokens a request used, estimated from what was sent ([Compaction.estimateTokens]: about four characters a token)
 * when the provider reported none. Two places need it:
 *
 * - The compaction threshold (#528): a server that sends no usage (one that refuses `stream_options`, many local
 *   servers) would otherwise never reach it, and the threshold is the only protection there (docs/design/compaction.md).
 * - An attempt that failed after the provider started answering (#529): it was billed, but no turn reports it.
 * - A reply that completed without usage (#858), for the task budget and a helper's limits only ([reply]): receipts,
 *   Insights and the stored message keep showing only what the provider reported.
 */
internal object UsageEstimate {
    /** What [request] sends: its system prompt, tools and messages. */
    fun input(request: ChatRequest): Int =
        Compaction.estimateTokens(request.system) +
            Compaction.estimateTokens(request.messages) +
            request.tools.sumOf { Compaction.estimateTokens(it.name) + Compaction.estimateTokens(it.description) + Compaction.estimateTokens(it.inputSchema.toString()) }

    /** [request]'s estimated input and [outputChars] characters of reply as [TokenUsage]; [pictures]: some came too, and nothing says how many tokens they were. */
    fun of(request: ChatRequest, outputChars: Int, pictures: Boolean = false): TokenUsage =
        TokenUsage(
            input = input(request), output = (outputChars + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN, imageOutput = 0.takeIf { pictures },
            audioInput = request.messages.sumOf { m -> m.attachments.sumOf(AudioInput::contextTokens) }.takeIf { it > 0 },
        )

    /**
     * What a completed reply to [request] counts toward budgets when the provider reported no usage for it ([unreported]):
     * the request, and the reply's text, [reasoningChars] of reasoning, its calls' names and arguments, and whether it had
     * [pictures]. Null when it reported usage.
     */
    fun reply(request: ChatRequest, turn: AssistantTurn, reasoningChars: Int = 0, pictures: Boolean = false): TokenUsage? {
        if (!unreported(turn.usage)) return null
        return of(request, turn.text.length + reasoningChars + turn.toolCalls.sumOf { it.name.length + it.argumentsJson.length }, pictures)
    }

    /** No usage, or one that says nothing (input and output both 0), as some servers send. */
    fun unreported(usage: TokenUsage?): Boolean = usage == null || (usage.input == 0 && usage.output == 0)

    private const val CHARS_PER_TOKEN = 4
}
