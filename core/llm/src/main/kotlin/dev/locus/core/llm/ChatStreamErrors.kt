package dev.locus.core.llm

import kotlinx.serialization.json.JsonObject

/**
 * An `error` chunk in a Chat Completions stream, as an [LlmException] classified like the same error anywhere else
 * (#525). Errors after the stream opened come in two shapes:
 *
 * - OpenRouter puts the HTTP code it would have used in `code` (openrouter.ai/docs/api-reference/errors): classified
 *   as that response would have been ([httpError]), with the wait it asked for and the provider's words.
 * - OpenAI and the servers that copy it send `{"message", "type", "param", "code"}` with a string or null `code`
 *   (`{"type":"server_error","code":null}` for a fault on their side). `code`, else `type`, goes through the table the
 *   Responses adapter uses for the same codes ([responsesFailure]), so a brief server fault or rate limit mid-stream
 *   is retried, rotates the key and fails over to a backup model rather than ending the chat.
 *
 * An error object that names nothing (no code, no type, no message) is treated as a transient fault, as the Responses
 * adapter treats a `response.failed` that says nothing.
 */
internal fun streamError(provider: String, error: JsonObject): LlmException {
    val body = LlmJson.encodeToString(JsonObject.serializer(), JsonObject(mapOf("error" to error)))
    val code = error.string("code")?.trim()?.takeIf { it.isNotEmpty() }
    val type = error.string("type")?.trim()?.takeIf { it.isNotEmpty() }
    val message = error.string("message")?.trim()?.takeIf { it.isNotEmpty() }
    val status = code?.toIntOrNull()
    return when {
        status != null -> httpError(provider, status, body)
        code == null && type == null && message == null ->
            LlmException("$provider stream error with no details.", retryable = true, kind = LlmFailure.TRANSIENT, rawBody = body)
        else -> {
            // The code is the more specific of the two; a code the table doesn't know may still have a type it does.
            val kind = responsesFailure(code, message).takeUnless { it == LlmFailure.OTHER } ?: responsesFailure(type, message)
            LlmException("$provider stream error: ${message ?: code ?: type}", retryable = kind in RETRYABLE, kind = kind, rawBody = body, errorCode = code ?: type)
        }
    }
}

private val RETRYABLE = setOf(LlmFailure.TRANSIENT, LlmFailure.RATE_LIMIT, LlmFailure.OVERLOADED)
