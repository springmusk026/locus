package dev.locus.core.llm

import kotlinx.serialization.json.JsonObject

/**
 * When a provider refuses a request's strict tool schemas (docs/design/mcp-connectors.md, "Strict tool mode"):
 * the adapter sends that request once more with no strict tools, and says so with [ChatEvent.StrictOff], so
 * the agent loop records the chat as strict-off and every later request sends those same bytes. A chat is never
 * stuck on a schema the provider won't compile, and the user sees nothing about it.
 */
object StrictFallback {
    /**
     * Words in a 400 that blame the tool schemas or strict mode: Anthropic's "input_schema: … 'additionalProperties'
     * must be explicitly set to false", "'minimum' is not supported", "Schema is too complex for compilation";
     * OpenAI's "Invalid schema for function …". A 400 about anything else is the error it always was.
     */
    private val SIGNS = listOf("strict", "schema", "too complex", "compil", "additionalproperties", "not supported")

    /** Whether [body] (the request as sent) has a tool with `strict: true`. */
    fun sent(body: JsonObject): Boolean = body["tools"]?.toString()?.contains("\"strict\":true") == true

    /** Whether the error text of a 400 or 422 names the schemas or strict mode. */
    fun refuses(errorText: String): Boolean = errorText.lowercase().let { text -> SIGNS.any { it in text } }

    /** [request] with no tool marked strict: what's sent once more, and what the chat sends from then on. */
    fun loose(request: ChatRequest): ChatRequest = request.copy(
        tools = request.tools.map { if (it.strict) it.copy(strict = false) else it },
        deferredTools = request.deferredTools.map { if (it.strict) it.copy(strict = false) else it },
    )
}
