package dev.locus.core.model

/** Why a field can't be added to a provider's requests ([RequestFieldRules]): what Locus already decides with it. */
enum class FieldOwner {
    /** The model, and which other models may answer instead. */
    MODEL,

    /** The conversation and the system prompt. */
    CONVERSATION,

    /** Tools, the choice between them, and tools the provider would run by itself, past Locus's approvals. */
    TOOLS,

    /** How the reply comes back: streamed, with usage, one reply per request. */
    REPLY,

    /** Thinking and effort. */
    THINKING,

    /** The output limit and the token budget. */
    LIMIT,

    /** Compaction, and conversations the provider keeps. */
    HISTORY,

    /** The prompt cache. */
    CACHE,
}

/**
 * The fields of each API's request that are Locus's own, so an added field ([RequestFields], #898) can't be one of
 * them (docs/design/request-fields.md). Two kinds, treated the same:
 *
 * - **written**: everything the adapter's `buildBody` can write. `RequestFieldsOwnedTest` (core/llm) builds each adapter's
 *   requests and reads its source, and fails when it writes a field that isn't here.
 * - **reserved**: fields Locus doesn't send but that would get around something it decides: a tool the provider runs
 *   with no approval, a second limit, another model, a conversation kept on the server. From the providers' API
 *   references, read 2026-12-24: platform.claude.com/docs/en/api/messages/create, developers.openai.com (Chat
 *   Completions and Responses, create), openrouter.ai/docs/api-reference/chat-completion and Google's v1beta
 *   discovery document (`GenerateContentRequest`, `GenerationConfig`).
 *
 * A path such as `output_config.effort` owns that key only: its object stays open for the others, merged key by key.
 * Names are compared without case and underscores ([normalize]): Gemini takes `max_output_tokens` for `maxOutputTokens`,
 * and some servers match names in any case.
 */
object RequestFieldRules {
    private val ANTHROPIC = mapOf(
        FieldOwner.MODEL to listOf("model", "anthropic_version", "fallbacks"),
        FieldOwner.CONVERSATION to listOf("messages", "system"),
        FieldOwner.TOOLS to listOf("tools", "tool_choice", "mcp_servers", "container"),
        FieldOwner.REPLY to listOf("stream"),
        FieldOwner.THINKING to listOf("thinking", "output_config.effort"),
        FieldOwner.LIMIT to listOf("max_tokens", "output_config.task_budget"),
        FieldOwner.HISTORY to listOf("context_management", "compaction", "thread", "resumption"),
        FieldOwner.CACHE to listOf("cache_control"),
    )

    private val CHAT = mapOf(
        FieldOwner.MODEL to listOf("model", "models", "route", "preset"),
        FieldOwner.CONVERSATION to listOf("messages", "prompt", "input"),
        FieldOwner.TOOLS to listOf(
            "tools", "tool_choice", "functions", "function_call", "web_search_options", "search_parameters", "plugins",
            "deferred_tools", "stop_server_tools_when", "mcp_servers",
        ),
        FieldOwner.REPLY to listOf("stream", "stream_options.include_usage", "n"),
        FieldOwner.THINKING to listOf("reasoning_effort", "reasoning"),
        FieldOwner.LIMIT to listOf("max_completion_tokens", "max_tokens", "max_output_tokens"),
        FieldOwner.HISTORY to listOf("transforms"),
        FieldOwner.CACHE to listOf("cache_control", "session_id", "prompt_cache_key", "prompt_cache_options", "prompt_cache_retention"),
    )

    private val RESPONSES = mapOf(
        FieldOwner.MODEL to listOf("model", "models"),
        FieldOwner.CONVERSATION to listOf("input", "instructions", "prompt", "messages"),
        FieldOwner.TOOLS to listOf("tools", "tool_choice", "multi_agent", "plugins"),
        FieldOwner.REPLY to listOf("stream", "stream_options", "background", "background_options"),
        FieldOwner.THINKING to listOf("reasoning", "reasoning_effort", "include"),
        FieldOwner.LIMIT to listOf("max_output_tokens", "max_tokens", "max_completion_tokens"),
        FieldOwner.HISTORY to listOf("store", "previous_response_id", "conversation", "context_management", "truncation"),
        FieldOwner.CACHE to listOf("prompt_cache_key", "prompt_cache_options", "prompt_cache_retention", "cache_control", "session_id"),
    )

    private val GEMINI = mapOf(
        FieldOwner.MODEL to listOf("model"),
        FieldOwner.CONVERSATION to listOf("contents", "systemInstruction"),
        FieldOwner.TOOLS to listOf("tools", "toolConfig"),
        FieldOwner.REPLY to listOf("generationConfig.candidateCount"),
        FieldOwner.THINKING to listOf("generationConfig.thinkingConfig"),
        FieldOwner.LIMIT to listOf("generationConfig.maxOutputTokens"),
        FieldOwner.HISTORY to listOf("continuationToken"),
        FieldOwner.CACHE to listOf("cacheControl", "cachedContent"),
    )

    private val BY_FORMAT: Map<ApiFormat, Map<String, FieldOwner>> = mapOf(
        ApiFormat.ANTHROPIC_MESSAGES to ANTHROPIC,
        ApiFormat.OPENAI_CHAT to CHAT,
        ApiFormat.OPENAI_RESPONSES to RESPONSES,
        ApiFormat.GEMINI to GEMINI,
    ).mapValues { (_, owners) -> owners.flatMap { (owner, paths) -> paths.map { normalize(it) to owner } }.toMap() }

    /**
     * Fields Locus writes only for a setting that has a switch of its own (fast mode, [FastMode]) and that stay the user's
     * to add: an added one is sent as it is, and Locus then leaves its own out.
     */
    private val YIELDS = mapOf(
        ApiFormat.ANTHROPIC_MESSAGES to "speed", ApiFormat.OPENAI_CHAT to "servicetier", ApiFormat.OPENAI_RESPONSES to "servicetier",
    )

    /** Whether Locus leaves its own [name] out when the user added one ([YIELDS]). */
    fun yields(format: ApiFormat, name: String): Boolean = YIELDS[format] == normalize(name)

    /** Whether providers of [format] take added fields: not a ChatGPT sign-in, and not the phone's own models. */
    fun supports(format: ApiFormat): Boolean = format in BY_FORMAT

    /** What Locus decides with the field at [path] (`output_config.effort`) of [format], or null when it's free. */
    fun owner(format: ApiFormat, path: String): FieldOwner? = BY_FORMAT[format]?.get(normalize(path))

    /** Whether the object at [path] is shared: Locus owns some of its keys, and the others are free. */
    fun shared(format: ApiFormat, path: String): Boolean = normalize(path).let { p -> BY_FORMAT[format].orEmpty().keys.any { it.startsWith("$p.") } }

    /** [name] as names are compared: no case, no underscores. */
    fun normalize(name: String): String = name.lowercase().replace("_", "")
}
