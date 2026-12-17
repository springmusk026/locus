package dev.locus.core.llm

import dev.locus.core.model.Message
import dev.locus.core.model.Part

/**
 * Tool-call ids Locus makes up, and the rule that every call of a chat has its own (#521).
 *
 * Approvals, `ask_user` answers, the chat's cards and crash recovery find a call by its id. Providers that issue
 * ids (Anthropic `toolu_…`, OpenAI `call_…`) make them unique; on-device engines and OpenAI-compatible servers that
 * send none used to get `call_1`, `call_2` in every reply, so the same id came back in every step and every chat.
 * Made-up ids now carry a random part per reply ([replyPrefix]), and a server's id that the chat already used,
 * or that repeats within the reply, is replaced ([unique]) before the turn leaves the adapter.
 */
object CallIds {
    /** `call_3f9a1c2b07de_`: the start of every id made up for one reply; the call's number follows. */
    fun replyPrefix(): String = "call_" + randomHex() + "_"

    /** The ids of every call in [messages]: ids a new call must not reuse. */
    fun used(messages: List<Message>): Set<String> = messages.flatMapTo(HashSet()) { m -> m.parts.filterIsInstance<Part.ToolCall>().map { it.id } }

    /**
     * [calls] with each blank id, each id in [used], and each repeat within [calls] replaced by a fresh one, in
     * order; the others are kept as the provider sent them.
     */
    fun unique(calls: List<Part.ToolCall>, used: Set<String>): List<Part.ToolCall> {
        if (calls.none { it.id.isBlank() || it.id in used } && calls.map { it.id }.toSet().size == calls.size) return calls
        val prefix = replyPrefix()
        val seen = HashSet(used)
        return calls.mapIndexed { i, call ->
            if (call.id.isNotBlank() && seen.add(call.id)) call else call.copy(id = "$prefix$i").also { seen += it.id }
        }
    }

    private fun randomHex(): String = java.util.UUID.randomUUID().toString().replace("-", "").take(RANDOM_HEX)

    /** 48 random bits: unique among a phone's calls in practice; short enough to read in a log. */
    private const val RANDOM_HEX = 12
}
