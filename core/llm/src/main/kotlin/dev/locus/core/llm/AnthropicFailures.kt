package dev.locus.core.llm

import dev.locus.core.model.AnthropicCloud
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText

/**
 * Anthropic failures Locus words itself, on top of [httpError]: replies the adapter discards for their stop reason,
 * a model the account can't use without data retention, and what Amazon Bedrock and Vertex AI refuse a model for.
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
     * Bedrock's 400 for a bare model id that needs an inference profile in the region: "Invocation of model ID
     * anthropic.claude-opus-5 with on-demand throughput isn’t supported. Retry your request with the ID or ARN of an
     * inference profile that contains this model." (Anthropic's Bedrock page, claude-on-amazon-bedrock-legacy, read 2026-12-23).
     */
    private const val PROFILE_WORDS = "on-demand throughput"

    /**
     * Bedrock's 400 for a model that needs the data retention mode `aws_review`: a ValidationException whose exact words
     * aren't documented (the model listing says "This model is not available under data retention mode 'default'."),
     * so any mention of data retention (AWS's data retention page, read 2026-12-23).
     */
    private const val BEDROCK_RETENTION_WORDS = "data retention"

    /** Vertex's 403 for a model that needs data sharing with Anthropic (Anthropic's Google Cloud page, read 2026-12-23). */
    private const val SHARING_WORDS = "requires data sharing"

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
     * [httpError] for Anthropic's [status] and [body], with a refusal Locus can say what to do about worded so
     * ([worded]). Retrying can't help and another key of the same account can't either: not retryable, not a key
     * problem ([LlmFailure.OTHER], so no other key is tried and no new token minted); the status and body stay for
     * Diagnostics. [cloud] is the request's platform, null for Anthropic's API and other hosts.
     */
    fun http(status: Int, body: String, retryAfterMs: Long?, model: String, cloud: AnthropicCloud? = null): LlmException {
        val e = httpError("Anthropic", status, body, retryAfterMs)
        val text = worded(status, body, model, cloud) ?: return e
        return LlmException(
            text.english, status, retryable = false, kind = LlmFailure.OTHER, retryAfterMs = e.retryAfterMs,
            rawBody = e.rawBody ?: body.takeIf { it.isNotBlank() }, errorCode = e.errorCode, text = text,
        )
    }

    /**
     * The words for a refusal of [model] Locus knows what to do about, or null: on Bedrock a 400 for a bare id that
     * needs an inference profile ([LlmErrorText.Kind.BEDROCK_PROFILE_NEEDED]) or for data retention
     * ([LlmErrorText.Kind.BEDROCK_DATA_RETENTION]); on Vertex a 403 for data sharing
     * ([LlmErrorText.Kind.VERTEX_DATA_SHARING]); on any host Anthropic's 400 for data retention: "In order to access
     * this model, your organization or workspace must have data retention enabled." ([LlmErrorText.Kind.DATA_RETENTION];
     * a gateway passes the same 400 through).
     */
    private fun worded(status: Int, body: String, model: String, cloud: AnthropicCloud?): LlmErrorText? {
        val bad = status == HTTP_BAD_REQUEST
        fun says(words: String) = body.contains(words, ignoreCase = true)
        return when {
            cloud is AnthropicCloud.Bedrock && bad && says(PROFILE_WORDS) -> LlmErrorText(LlmErrorText.Kind.BEDROCK_PROFILE_NEEDED, listOf(model))
            cloud is AnthropicCloud.Bedrock && bad && says(BEDROCK_RETENTION_WORDS) ->
                LlmErrorText(LlmErrorText.Kind.BEDROCK_DATA_RETENTION, listOf(model, cloud.region, cloud.endpoint(model).retentionCommand(cloud.region)))
            cloud is AnthropicCloud.Vertex && status == HTTP_FORBIDDEN && says(SHARING_WORDS) ->
                LlmErrorText(LlmErrorText.Kind.VERTEX_DATA_SHARING, listOf(model, cloud.location))
            bad && says(RETENTION_WORDS) -> LlmErrorText(LlmErrorText.Kind.DATA_RETENTION, listOf(model))
            else -> null
        }
    }

    /** [response]'s failure ([http]) when it isn't a success, as [throwIfFailed] reads it. */
    suspend fun throwIfFailed(response: HttpResponse, model: String, cloud: AnthropicCloud? = null) {
        val code = response.status.value
        if (code in HTTP_OK..HTTP_LAST_SUCCESS) return
        val body = runCatching { response.bodyAsText() }.getOrDefault("").take(MAX_BODY)
        throw http(code, body, response.retryAfterMs(), model, cloud)
    }

    private const val HTTP_OK = 200
    private const val HTTP_LAST_SUCCESS = 299
    private const val HTTP_BAD_REQUEST = 400
    private const val HTTP_FORBIDDEN = 403
    private const val MAX_BODY = 2000
}
