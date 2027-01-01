package dev.locus.core.llm

import dev.locus.core.model.TokenUsage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * Gemini failures, stop reasons and usage as Locus's own types.
 *
 * Errors (https://aistudio.google.com/docs/api-errors.md?generate-content=true, read 2026-12-18) are
 * `{"error": {"code", "message", "status", "details"}}` and go through [httpError] like every adapter's: 429
 * `RESOURCE_EXHAUSTED` is a rate limit with `RetryInfo.retryDelay` (or a daily quota, whose `QuotaFailure` names a
 * day), 402 `RESOURCE_EXHAUSTED` (prepaid credit used up) a billing limit, 403 `PERMISSION_DENIED` a refused key,
 * 500, 503 and 504 transient, and a 400 whose message says the input token count exceeds the maximum a context
 * overflow ([ContextOverflow]). Two things are Gemini's own: a key that isn't valid is a 400 `INVALID_ARGUMENT`
 * whose `ErrorInfo.reason` is `API_KEY_INVALID` (taken as a refused key, so the key pool tries another), and the
 * error's `status` is kept as [LlmException.errorCode].
 */
internal object GeminiErrors {
    /** `ErrorInfo.reason` values that mean the key itself was refused, whatever the status. */
    private val KEY_REASONS = setOf("API_KEY_INVALID", "API_KEY_EXPIRED", "API_KEY_SERVICE_BLOCKED")

    /** A failed response ([status], [body]) as an [LlmException]. */
    fun http(provider: String, status: Int, body: String, retryAfterMs: Long? = null): LlmException {
        val e = httpError(provider, status, body, retryAfterMs)
        val error = errorObject(body)
        val keyRefused = error?.let(::reasons)?.any { it in KEY_REASONS } == true
        val kind = if (keyRefused && e.kind == LlmFailure.OTHER) LlmFailure.AUTH else e.kind
        // A server fault's status (INTERNAL, UNAVAILABLE) is left out: core/agent RunFailure reads a repeated
        // TRANSIENT failure without a code as a likely request problem, as for other providers' 500s.
        val code = error?.string("status")?.takeIf { it.isNotBlank() && status < SERVER_ERRORS }
        if (kind == e.kind && code == null) return e
        return LlmException(e.message.orEmpty(), e.httpStatus, e.retryable, e.cause, kind, e.retryAfterMs, e.rawBody, e.errorCode ?: code, e.requestId, e.responseId, e.text)
    }

    /** An `error` object sent as a stream event after the response started: classified by its own HTTP code. */
    fun stream(provider: String, error: JsonObject): LlmException {
        val body = LlmJson.encodeToString(JsonObject.serializer(), JsonObject(mapOf("error" to error)))
        val code = error.string("code")?.toIntOrNull()
        return if (code != null && code >= HTTP_ERRORS) http(provider, code, body) else streamError(provider, error)
    }

    private fun errorObject(body: String): JsonObject? =
        runCatching { (LlmJson.parseToJsonElement(body) as? JsonObject)?.get("error") as? JsonObject }.getOrNull()

    private fun reasons(error: JsonObject): List<String> =
        (error["details"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.string("reason") }

    /**
     * Finish reasons and block reasons from the API reference (https://aistudio.google.com/api-reference/generate-content,
     * `Candidate.finishReason`, `PromptFeedback.blockReason`): the candidate or prompt was stopped by a content filter.
     * The reply ends as a refusal, with the reason as its detail.
     */
    private val BLOCKED = setOf(
        "SAFETY", "RECITATION", "LANGUAGE", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "IMAGE_SAFETY", "IMAGE_PROHIBITED_CONTENT",
        "IMAGE_RECITATION", "ESCALATION", "PUP_LIMITED_DISABLED",
    )

    /** The model wrote a call or response that couldn't be read: the same request usually succeeds. */
    private val MALFORMED = setOf("MALFORMED_FUNCTION_CALL", "MALFORMED_RESPONSE")

    fun blocked(reason: String?): Boolean = reason in BLOCKED

    /** How a reply that ended with [finishReason] stopped; [calls]: it has function calls. */
    fun stopReason(finishReason: String?, calls: Boolean): StopReason = when {
        finishReason in BLOCKED -> StopReason.REFUSAL
        finishReason == "MAX_TOKENS" || finishReason == "CONTINUATION" -> StopReason.MAX_TOKENS
        calls -> StopReason.TOOL_USE
        finishReason == "STOP" -> StopReason.END_TURN
        else -> StopReason.OTHER
    }

    /**
     * The failure a finish reason is, or null when it ends an ordinary reply. A malformed call is retried; a missing
     * thought signature means the request itself was wrong, which sending it again won't change.
     */
    fun finishFailure(provider: String, finishReason: String?, message: String?): LlmException? {
        val detail = message?.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
        return when (finishReason) {
            in MALFORMED -> LlmException("$provider stopped the reply ($finishReason)$detail", retryable = true, kind = LlmFailure.TRANSIENT, errorCode = finishReason)
            "MISSING_THOUGHT_SIGNATURE" -> LlmException("$provider refused the conversation ($finishReason)$detail", errorCode = finishReason)
            else -> null
        }
    }

    /**
     * `usageMetadata` (API reference, `UsageMetadata`) as a [TokenUsage]. `promptTokenCount` includes the cached
     * part (`cachedContentTokenCount`, read from the implicit or explicit cache); `toolUsePromptTokenCount` is
     * input too. Thinking is billed as output ("response pricing is the sum of output tokens and thinking
     * tokens", thinking guide), so output is `candidatesTokenCount + thoughtsTokenCount`, with the thoughts also
     * as [TokenUsage.reasoning]. Pictures are in `candidatesTokenCount`, and `candidatesTokensDetails` says how much of
     * it they are ([TokenUsage.imageOutput]), as `promptTokensDetails` does for sound ([TokenUsage.audioInput]). The API reports no cache writes: Gemini 4's are estimated from the prompt size by
     * [GeminiCacheWrites], which [GeminiStream] applies to this.
     */
    fun usage(u: JsonObject): TokenUsage {
        val thoughts = u.int("thoughtsTokenCount") ?: 0
        return TokenUsage(
            input = (u.int("promptTokenCount") ?: 0) + (u.int("toolUsePromptTokenCount") ?: 0),
            output = (u.int("candidatesTokenCount") ?: 0) + thoughts,
            cacheRead = u.int("cachedContentTokenCount") ?: 0,
            reasoning = thoughts,
            imageOutput = tokensOf(u, "candidatesTokensDetails", "IMAGE"),
            audioInput = tokensOf(u, "promptTokensDetails", "AUDIO"),
        )
    }

    /** The [modality] part of [details] (`ModalityTokenCount`s: `modality`, `tokenCount`), null when there is none. */
    private fun tokensOf(u: JsonObject, details: String, modality: String): Int? = (u[details] as? JsonArray).orEmpty()
        .mapNotNull { it as? JsonObject }.filter { it.string("modality") == modality }.sumOf { it.int("tokenCount") ?: 0 }.takeIf { it > 0 }

    private const val HTTP_ERRORS = 400
    private const val SERVER_ERRORS = 500
}
