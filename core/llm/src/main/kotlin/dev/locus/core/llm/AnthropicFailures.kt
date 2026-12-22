package dev.locus.core.llm

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText

/**
 * Anthropic failures Locus words itself, on top of [httpError]: replies the adapter discards for their stop reason,
 * and a model the account can't use without data retention.
 */
internal object AnthropicFailures {
    /**
     * `stop_reason: "schema_enforcement_failed"` (HTTP 200): a strict tool call never matched its schema. The whole
     * response is discarded, none of its calls run and it stays out of the history; it is billed, and may be retried a
     * limited number of times (strict tool use docs, platform.claude.com/docs/en/agents-and-tools/tool-use/strict-tool-use,
     * read 2026-12-22). In a stream its `tool_use` block can stay open.
     */
    const val SCHEMA_ENFORCEMENT_FAILED = "schema_enforcement_failed"

    /** Locus's code for a reply with tool calls whose stop reason it doesn't know: discarded the same way. */
    const val UNKNOWN_STOP_REASON = "unknown_stop_reason"

    /** The codes whose replies are discarded: retried a few times only ([Failover.retriesFor]). */
    val DISCARDED_REPLY_CODES = setOf(SCHEMA_ENFORCEMENT_FAILED, UNKNOWN_STOP_REASON)

    /** The stop reasons Locus reads (`StreamAccumulator.finish` and `overflow`, and this one). */
    private val KNOWN_STOP_REASONS = setOf(
        "end_turn", "stop_sequence", "tool_use", "max_tokens", "refusal", "pause_turn",
        AnthropicChatModel.CONTEXT_WINDOW_EXCEEDED, SCHEMA_ENFORCEMENT_FAILED,
    )

    /** What Anthropic answers a model it won't serve without the organization's 30-day data retention (a 400). */
    private const val RETENTION_WORDS = "must have data retention enabled"

    /**
     * The failure a finished reply ends with instead of being used, or null to use it: [stopReason] is
     * `schema_enforcement_failed`, or present and unknown while the reply has tool calls ([hasCalls]), which Locus
     * can't tell are safe to run. A stop reason that's unknown without calls is an ordinary end (`StopReason.OTHER`),
     * and a missing one too: some gateways leave it out. Other hosts ([ownApi] false: not Anthropic's API, Bedrock or
     * Vertex) also have stop reasons of their own for an ordinary call, so theirs run as they always did; a call left
     * open there is dropped all the same ([AnthropicHistory.replyBlocks]). [model] names the model in the message.
     */
    fun discarded(stopReason: String?, hasCalls: Boolean, model: String, ownApi: Boolean = true): LlmException? = when {
        stopReason == SCHEMA_ENFORCEMENT_FAILED -> {
            val text = LlmErrorText(LlmErrorText.Kind.SCHEMA_FAILED, listOf(model))
            LlmException(text.english, retryable = true, errorCode = SCHEMA_ENFORCEMENT_FAILED, text = text)
        }
        stopReason != null && stopReason !in KNOWN_STOP_REASONS && hasCalls && ownApi -> {
            val text = LlmErrorText(LlmErrorText.Kind.UNKNOWN_STOP, listOf("Anthropic", stopReason))
            LlmException(text.english, retryable = true, errorCode = UNKNOWN_STOP_REASON, text = text)
        }
        else -> null
    }

    /**
     * [httpError] for Anthropic's [status] and [body], with a data retention refusal worded for what to do about it
     * ([LlmErrorText.Kind.DATA_RETENTION]): "In order to access this model, your organization or workspace must have
     * data retention enabled." Retrying can't help and another key of the same workspace can't either; the status and
     * body stay for Diagnostics. Any host: a gateway or cloud passes the same 400 through.
     */
    fun http(status: Int, body: String, retryAfterMs: Long?, model: String): LlmException {
        val e = httpError("Anthropic", status, body, retryAfterMs)
        if (status != HTTP_BAD_REQUEST || !body.contains(RETENTION_WORDS, ignoreCase = true)) return e
        val text = LlmErrorText(LlmErrorText.Kind.DATA_RETENTION, listOf(model))
        return LlmException(
            text.english, status, retryable = false, kind = LlmFailure.OTHER, retryAfterMs = e.retryAfterMs,
            rawBody = e.rawBody ?: body.takeIf { it.isNotBlank() }, errorCode = e.errorCode, text = text,
        )
    }

    /** [response]'s failure ([http]) when it isn't a success, as [throwIfFailed] reads it. */
    suspend fun throwIfFailed(response: HttpResponse, model: String) {
        val code = response.status.value
        if (code in HTTP_OK..HTTP_LAST_SUCCESS) return
        val body = runCatching { response.bodyAsText() }.getOrDefault("").take(MAX_BODY)
        throw http(code, body, response.retryAfterMs(), model)
    }

    private const val HTTP_OK = 200
    private const val HTTP_LAST_SUCCESS = 299
    private const val HTTP_BAD_REQUEST = 400
    private const val MAX_BODY = 2000
}
