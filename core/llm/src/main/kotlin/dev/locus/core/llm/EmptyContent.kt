package dev.locus.core.llm

import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Turns with nothing in them, which strict providers refuse (#494). A reply that was all reasoning (Qwen-style
 * servers put a whole answer in `reasoning_content` and leave `content` empty) used to be stored as a turn, and
 * once its reasoning was stripped ([Message.forModel]) it went out as `{"role":"assistant","content":null}` with
 * no `tool_calls`. The Chat Completions spec allows `content` to be left out only "unless `tool_calls` or
 * `function_call` is specified" (openai/openai-openapi, ChatCompletionRequestAssistantMessage), so a validator
 * that follows it refuses the request, and every later request of the chat carries the same turn.
 *
 * Everything here works on the request as it is built, so chats stored before the fix are sent correctly
 * without a migration. On a history that has no empty turns it changes nothing, so the request's bytes (and
 * the prompt cache) stay what they were.
 */
object EmptyContent {
    /** What an empty tool result says instead, as a project rule's empty output does (core/agent `ProjectRuleHooks`). */
    const val NO_OUTPUT = "(no output)"

    /**
     * Words in a 400 or 422 that blame an empty message: UncensoredLabs' `content_required`, "content is required",
     * "empty content", and Moonshot's "must not be empty" (LiteLLM `llms/moonshot/chat/transformation.py`). Checked
     * after the usage, effort and cache retries, before the strict-schema one ([StrictFallback]), whose words
     * ("strict", "schema", "not supported" …) none of these contain.
     */
    private val SIGNS = listOf("content_required", "content is required", "empty content", "must not be empty")

    /** Whether the error text of a 400 or 422 says a message had no content. */
    fun refuses(errorText: String): Boolean = errorText.lowercase().let { text -> SIGNS.any { it in text } }

    /**
     * The failure for an empty-message refusal that came back from the strict shape too: what happened, in words,
     * rather than only the provider's code. The provider's body stays on it for Details. Not retried: the same
     * history fails the same way.
     */
    internal fun refused(provider: String, status: Int, body: String): LlmException {
        val text = LlmErrorText(LlmErrorText.Kind.EMPTY_CONTENT_REFUSED, listOf(provider, status.toString()))
        return LlmException(text.english, status, retryable = false, kind = LlmFailure.OTHER, rawBody = body.takeIf { it.isNotBlank() }, text = text)
    }

    /** An assistant turn with no text a provider would keep (blank or only whitespace) and no calls. */
    fun isEmptyAssistant(message: Message): Boolean = message.role == Role.ASSISTANT && message.text.isBlank() && message.toolCalls.isEmpty()

    /** A user message with no text and nothing attached: nothing for the model to read. Locus's notes are never blank. */
    fun isEmptyUser(message: Message): Boolean = message.role == Role.USER && message.text.isBlank() && message.attachments.isEmpty()

    /**
     * [messages] without the turns that carry nothing ([isEmptyAssistant], [isEmptyUser]): the same list when
     * there are none. For adapters that rebuild every turn from its parts (Chat Completions); one that replays a
     * turn's own payload keeps those turns as they were sent.
     */
    fun sendable(messages: List<Message>): List<Message> =
        if (messages.none { isEmptyAssistant(it) || isEmptyUser(it) }) messages else messages.filterNot { isEmptyAssistant(it) || isEmptyUser(it) }

    /** A tool result's text as sent: [NO_OUTPUT] for one that is empty or only whitespace. */
    fun toolOutput(content: String): String = content.ifBlank { NO_OUTPUT }

    /**
     * Whether the chat sends the strict content shape: a provider refused an empty message in it once, and the
     * turn that came back from the strict request carries [Part.StrictContent]. Read from the request alone, so
     * every request of the chat is built the same way, also after a restart.
     */
    fun strict(messages: List<Message>): Boolean = messages.any { it.role == Role.ASSISTANT && Part.StrictContent in it.parts }

    /**
     * Chat Completions messages in the strict content shape: consecutive `user` messages merged into one (some
     * validators and chat templates want the roles to alternate, and dropping an empty turn can put two user
     * messages side by side). Assistant `content` is already `""` rather than null in that shape (see
     * `OpenAiChatModel.toWireMessages`).
     */
    fun mergeUsers(wire: List<JsonObject>): List<JsonObject> = UserMerge.merge(wire)
}

/** Consecutive Chat Completions user messages as one, for [EmptyContent.mergeUsers]. */
private object UserMerge {
    fun merge(wire: List<JsonObject>): List<JsonObject> = buildList {
        for (message in wire) {
            val last = lastOrNull()
            if (last != null && last.role == USER && message.role == USER) set(size - 1, merged(last, message)) else add(message)
        }
    }

    private const val USER = "user"

    private val JsonObject.role: String? get() = (this["role"] as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** Two user messages as one: text joined by a blank line, or the parts of both in order when either has parts. */
    private fun merged(first: JsonObject, second: JsonObject): JsonObject {
        val a = first["content"]
        val b = second["content"]
        val textA = a.text()
        val textB = b.text()
        if (textA != null && textB != null) {
            return buildJsonObject {
                put("role", USER)
                put("content", listOf(textA, textB).filter { it.isNotEmpty() }.joinToString("\n\n"))
            }
        }
        return JsonObject(mapOf("role" to JsonPrimitive(USER), "content" to JsonArray(parts(a) + parts(b))))
    }

    /** [this] as plain string content, or null for parts or anything else. */
    private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun parts(content: JsonElement?): List<JsonElement> = when (content) {
        is JsonArray -> content
        is JsonPrimitive -> if (content.isString && content.content.isNotEmpty()) listOf(textPart(content.content)) else emptyList()
        else -> emptyList()
    }

    private fun textPart(text: String) = buildJsonObject {
        put("type", "text")
        put("text", text)
    }
}
