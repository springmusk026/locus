package dev.locus.core.agent

import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.LearnedProfile
import dev.locus.core.llm.ChatRequest
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.ToolSpec

/**
 * What filled the model's context in one request (`/context`, the context sheet): the request's prompt split
 * into [Section]s. Built from the exact [ChatRequest] the agent loop sent ([SentRequestLog]), never a rebuilt one.
 *
 * Each part is estimated with [Compaction.estimateTokens] (the estimate the agent loop uses when a provider
 * reports no usage). When the reply reported usage, [total] is the provider's prompt count and the sections are
 * the estimates scaled to sum to it exactly ([reported]); otherwise [total] is the sum of the estimates.
 *
 * Every adapter already reports [TokenUsage.input] as the whole prompt, cached parts included: Anthropic's
 * `input_tokens + cache_read_input_tokens + cache_creation_input_tokens`, OpenAI's `prompt_tokens` and
 * `input_tokens`, Gemini's `promptTokenCount` (+ `toolUsePromptTokenCount`), llama.cpp's prompt tokens with
 * the KV-cache reuse in them. So [total] is `input` as reported and [cached] is `cacheRead` within it.
 */
data class ContextBreakdown(
    /** The sections with something in them, in [Section] order; their tokens sum to [total]. */
    val sections: List<Share>,
    /** The request's prompt tokens: the provider's count when [reported], else the estimate. */
    val total: Int,
    /** [total] is the provider's count, and [sections] an estimated split of it. False: all of it is an estimate. */
    val reported: Boolean,
    /** Prompt tokens read from the provider's cache (on device: reused from the last turn); 0 when none were reported. */
    val cached: Int = 0,
    /** The chat model's context window; null when it isn't known. */
    val window: Int? = null,
    /** Tools sent to be loaded on demand (provider-native tool search): outside the context until looked up, so not counted. */
    val deferredTools: Int = 0,
    /** The request went to a model on the phone (LiteRT-LM or llama.cpp). */
    val onDevice: Boolean = false,
) {
    /** What a part of the prompt is. */
    enum class Section {
        /** Locus's own fixed text, and anything not matched to another part. */
        SYSTEM,

        /** The tool definitions sent up front. */
        TOOLS,

        /** The memory index (general and project), "About you" and the recent chats' titles. */
        MEMORY,

        /** The skill, connector and helper-type catalogues. */
        SKILLS,

        /** A project chat's `<project>` block: its folder, memory scope, and project and repository instructions. */
        PROJECT,

        /** The persona files (IDENTITY.md, SOUL.md, USER.md, AGENTS.md) and the user's custom instructions. */
        INSTRUCTIONS,

        /** The conversation: the user's and the model's messages, tool calls, attachments and summaries. */
        HISTORY,

        /** What tools returned. */
        TOOL_RESULTS,
    }

    data class Share(val section: Section, val tokens: Int)

    /** The part of [total] read from the cache, 0..1; null when none was reported. */
    val cachedShare: Float? get() = if (reported && total > 0 && cached > 0) (cached.toFloat() / total).coerceAtMost(1f) else null

    /** How full the window is, 0..1; null when the window isn't known. */
    val fraction: Float? get() = window?.takeIf { it > 0 }?.let { (total.toFloat() / it).coerceIn(0f, 1f) }

    /** [fraction] as a whole percentage, rounded down as the header's meter shows it; null when the window isn't known. */
    val percent: Int? get() = fraction?.let { (it * PERCENT).toInt() }

    /** [share]'s part of [total], 0..1. */
    fun shareOf(share: Share): Float = if (total > 0) share.tokens.toFloat() / total else 0f

    companion object {
        private const val PERCENT = 100

        /**
         * The breakdown of [request]. [usage] is what the provider reported for it (null or a zero prompt: none);
         * [tools] are the tools the model was given, [ChatRequest.tools] unless the adapter declares fewer (on device).
         */
        fun of(request: ChatRequest, usage: TokenUsage? = null, window: Int? = null, tools: List<ToolSpec> = request.tools, onDevice: Boolean = false): ContextBreakdown {
            val estimates = estimate(request, tools)
            val reported = usage?.takeIf { it.input > 0 }
            val total = reported?.input ?: estimates.sumOf { it.tokens }
            return ContextBreakdown(
                sections = if (reported != null) scaled(estimates, total) else estimates.filter { it.tokens > 0 },
                total = total,
                reported = reported != null,
                cached = reported?.cacheRead?.coerceIn(0, total) ?: 0,
                window = window?.takeIf { it > 0 },
                deferredTools = request.deferredTools.size,
                onDevice = onDevice,
            )
        }

        /** Each part's estimate, in [Section] order, zeros included. */
        internal fun estimate(request: ChatRequest, tools: List<ToolSpec>): List<Share> {
            val bySystem = SystemSections.split(request.system).groupBy({ it.first }, { Compaction.estimateTokens(it.second) }).mapValues { it.value.sum() }
            val results = request.messages.sumOf { m -> Compaction.estimateTokens(listOf(m.copy(parts = m.parts.filterIsInstance<dev.locus.core.model.Part.ToolResult>()))) }
            val history = (Compaction.estimateTokens(request.messages) - results).coerceAtLeast(0)
            val toolTokens = tools.sumOf { Compaction.estimateTokens(it.name) + Compaction.estimateTokens(it.description) + Compaction.estimateTokens(it.inputSchema.toString()) }
            return Section.entries.map { section ->
                Share(
                    section,
                    when (section) {
                        Section.TOOLS -> toolTokens
                        Section.HISTORY -> history
                        Section.TOOL_RESULTS -> results
                        else -> bySystem[section] ?: 0
                    },
                )
            }
        }

        /**
         * [estimates] scaled to sum to [total] exactly: each part's exact share rounded down, then the tokens left
         * over given one each to the parts with the largest remainders (ties to the earlier part). Zero parts are
         * dropped. With nothing estimated at all, [total] is the provider's own framing: the system prompt.
         */
        internal fun scaled(estimates: List<Share>, total: Int): List<Share> {
            val sum = estimates.sumOf { it.tokens.toLong() }
            return when {
                total <= 0 -> emptyList()
                sum <= 0L -> listOf(Share(Section.SYSTEM, total))
                else -> {
                    val exact = estimates.map { it.tokens.toLong() * total }
                    val counts = exact.map { it / sum }.toMutableList()
                    val left = (total - counts.sum()).toInt()
                    estimates.indices.sortedByDescending { exact[it] % sum }.take(left).forEach { counts[it]++ }
                    estimates.mapIndexed { i, s -> Share(s.section, counts[i].toInt()) }.filter { it.tokens > 0 }
                }
            }
        }
    }
}

/**
 * A system prompt cut into its parts, by the blocks [SystemPrompt.build] and [AgentHome.snapshot] put in it:
 * tagged blocks at the start of a line (`<memory_index>`, `<project>`, `<identity file="IDENTITY.md">`, …), then
 * "The user's instructions:" up to the notes [dev.locus.core.data] appends after the prompt (MCP-first, tool
 * discovery, temporary chat). Everything else is Locus's own text ([ContextBreakdown.Section.SYSTEM]).
 */
internal object SystemSections {
    private val TAGS: Map<String, ContextBreakdown.Section> = buildMap {
        AgentHome.PersonaFile.entries.forEach { put(it.tag, ContextBreakdown.Section.INSTRUCTIONS) }
        put(LearnedProfile.TAG, ContextBreakdown.Section.MEMORY)
        put("memory_index", ContextBreakdown.Section.MEMORY)
        put("project_memory_index", ContextBreakdown.Section.MEMORY)
        put("recent_chats", ContextBreakdown.Section.MEMORY)
        put("project", ContextBreakdown.Section.PROJECT)
        put("available_skills", ContextBreakdown.Section.SKILLS)
        put("available_connectors", ContextBreakdown.Section.SKILLS)
        put("available_agents", ContextBreakdown.Section.SKILLS)
    }

    /** An opening tag at the start of a line, its name followed by `>` or a space (so `<project>` isn't `<project_memory_index>`). */
    private val OPEN = Regex("(?m)^<(" + TAGS.keys.joinToString("|") { Regex.escape(it) } + ")(?=[ >])")

    private val INSTRUCTIONS = Regex("(?m)^" + Regex.escape("The user's instructions:") + "$")

    /** What ConversationRepository appends after the prompt, each after a blank line: Locus's text, not the user's. */
    private val NOTES = listOf("Services through MCP: ", ToolDiscovery.PROMPT_NOTE, ChatPolicy.TEMPORARY_PROMPT_NOTE).map { "\n\n$it" }

    /** [system] as consecutive pieces with the part each belongs to; joined, the pieces are [system]. */
    fun split(system: String): List<Pair<ContextBreakdown.Section, String>> {
        val out = mutableListOf<Pair<ContextBreakdown.Section, String>>()
        fun add(part: ContextBreakdown.Section, from: Int, to: Int) {
            if (to > from) out += part to system.substring(from, to)
        }
        var at = 0
        var plain = 0
        var done = false
        while (!done && at < system.length) {
            val tag = OPEN.find(system, at)
            val instructions = INSTRUCTIONS.find(system, at)
            val close = tag?.let { system.indexOf("</${it.groupValues[1]}>", it.range.last) } ?: -1
            when {
                instructions != null && (tag == null || instructions.range.first < tag.range.first) -> {
                    val end = NOTES.mapNotNull { n -> system.indexOf(n, instructions.range.last).takeIf { it >= 0 } }.minOrNull() ?: system.length
                    add(ContextBreakdown.Section.SYSTEM, plain, instructions.range.first)
                    add(ContextBreakdown.Section.INSTRUCTIONS, instructions.range.first, end)
                    plain = end
                    done = true
                }
                tag == null -> done = true
                // Never closed: not a block, so Locus's text.
                close < 0 -> at = tag.range.last + 1
                else -> {
                    val name = tag.groupValues[1]
                    val end = close + name.length + CLOSE_EXTRA
                    add(ContextBreakdown.Section.SYSTEM, plain, tag.range.first)
                    add(TAGS.getValue(name), tag.range.first, end)
                    plain = end
                    at = end
                }
            }
        }
        add(ContextBreakdown.Section.SYSTEM, plain, system.length)
        return out
    }

    /** `</` and `>` around a closing tag's name. */
    private const val CLOSE_EXTRA = 3
}
