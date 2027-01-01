package dev.locus.core.llm

import dev.locus.core.llm.CheckOutcome.FAIL
import dev.locus.core.llm.CheckOutcome.PASS
import dev.locus.core.llm.CheckOutcome.SKIPPED
import dev.locus.core.llm.ConnectionCheck.CONNECTION
import dev.locus.core.llm.ConnectionCheck.STREAMING
import dev.locus.core.llm.ConnectionCheck.TOOLS
import dev.locus.core.llm.ConnectionCheck.USAGE
import kotlinx.serialization.json.JsonObject

/**
 * Reads what a [ConnectionTest] request ended with. A finished reply is checked for usage and the tool call; a
 * failed request is put down to the first check it shows failing, and the checks after that are SKIPPED.
 */
internal object ConnectionVerdict {

    /** The stream finished; [turn] is its Completed turn (null: it ended without one). */
    fun completed(turn: AssistantTurn?): ConnectionReport {
        if (turn == null) return failedAt(STREAMING, ConnectionProblem.NOT_STREAMED)
        val usage = turn.usage
        val counted = usage != null && usage.input + usage.cacheRead + usage.cacheWrite > 0
        return ConnectionReport(
            listOf(
                CheckResult(CONNECTION, PASS),
                CheckResult(STREAMING, PASS),
                if (counted) CheckResult(USAGE, PASS, usage = usage) else CheckResult(USAGE, FAIL, ConnectionProblem.NO_USAGE),
                tools(turn),
            ),
        )
    }

    /** The request failed with [error]; [started]: some of the stream had arrived. */
    fun failed(error: Throwable, started: Boolean): ConnectionReport {
        val llm = error.llmFailure()
        return when {
            error is ConnectionTimeout -> if (started) failedAt(STREAMING, ConnectionProblem.TIMEOUT) else failedAt(CONNECTION, ConnectionProblem.TIMEOUT)
            // A dropped or idle connection after the reply began is a cut-off stream; before it, nothing answered.
            llm?.httpStatus == null && !started && isTimeout(error) -> failedAt(CONNECTION, ConnectionProblem.TIMEOUT)
            llm?.httpStatus == null && isNetwork(error) -> if (started) failedAt(STREAMING, ConnectionProblem.CUT_OFF) else failedAt(CONNECTION, ConnectionProblem.UNREACHABLE)
            llm == null -> failedAt(CONNECTION, ConnectionProblem.OTHER, detail = error.message ?: error::class.java.simpleName)
            else -> refused(llm, started)
        }
    }

    /** A failure the provider (or the adapter reading its reply) reported. */
    private fun refused(e: LlmException, started: Boolean): ConnectionReport {
        val problem = problemOf(e, started)
        // Whole: the caller scrubs it before shortening it (ConnectionErrors.short), so no key is cut in half first.
        val detail = e.message
        return when (problem) {
            ConnectionProblem.TOOLS_UNSUPPORTED -> ConnectionReport(
                listOf(
                    CheckResult(CONNECTION, PASS),
                    CheckResult(STREAMING, SKIPPED),
                    CheckResult(USAGE, SKIPPED),
                    CheckResult(TOOLS, FAIL, problem, e.httpStatus, detail),
                ),
            )
            ConnectionProblem.CUT_OFF, ConnectionProblem.NOT_STREAMED -> failedAt(STREAMING, problem)
            else -> failedAt(CONNECTION, problem, e.httpStatus, detail)
        }
    }

    private fun problemOf(e: LlmException, started: Boolean): ConnectionProblem {
        val status = e.httpStatus
        val text = listOfNotNull(e.rawBody, e.message, e.errorCode).joinToString("\n")
        // 403 is "access denied" as often as a bad key (Azure: public access disabled, network rules), so only 401
        // and the provider's own key errors are a wrong key; a 403 shows its status and message.
        val byKind = KIND_PROBLEMS[e.kind]?.takeUnless { it == ConnectionProblem.WRONG_KEY && status == HTTP_FORBIDDEN }
        return byKind ?: when {
            status == null -> withoutStatus(e, started)
            ConnectionErrors.modelNotFound(status, text) -> ConnectionProblem.MODEL_NOT_FOUND
            ConnectionErrors.toolsRefused(status, text) -> ConnectionProblem.TOOLS_UNSUPPORTED
            status == HTTP_NOT_FOUND || status == HTTP_METHOD_NOT_ALLOWED -> ConnectionProblem.WRONG_URL
            else -> ConnectionProblem.OTHER
        }
    }

    /**
     * A failure with no status came after a 2xx: a body that ended early or wasn't a stream is how adapters report
     * it ([streamCutOff], [sseJson]: retryable, no code); an error event in the stream is the provider's own.
     */
    private fun withoutStatus(e: LlmException, started: Boolean): ConnectionProblem = when {
        e.kind != LlmFailure.TRANSIENT || e.errorCode != null -> ConnectionProblem.OTHER
        started -> ConnectionProblem.CUT_OFF
        else -> ConnectionProblem.NOT_STREAMED
    }

    /** Failures whose kind says it all, whatever the status. */
    private val KIND_PROBLEMS = mapOf(
        LlmFailure.AUTH to ConnectionProblem.WRONG_KEY,
        LlmFailure.QUOTA to ConnectionProblem.QUOTA,
        LlmFailure.RATE_LIMIT to ConnectionProblem.RATE_LIMITED,
    )

    /** [check] failed with [problem]; the checks before it passed and those after it were skipped. */
    private fun failedAt(check: ConnectionCheck, problem: ConnectionProblem, status: Int? = null, detail: String? = null) = ConnectionReport(
        ConnectionCheck.entries.map {
            when {
                it < check -> CheckResult(it, PASS)
                it == check -> CheckResult(it, FAIL, problem, status, detail)
                else -> CheckResult(it, SKIPPED)
            }
        },
    )

    private fun tools(turn: AssistantTurn): CheckResult {
        val call = turn.toolCalls.firstOrNull { it.name == ConnectionTest.TOOL_NAME }
        val problem = when {
            call != null -> ConnectionProblem.TOOL_ARGS_INVALID.takeIf { !isObject(call.argumentsJson) }
            turn.stopReason == StopReason.MAX_TOKENS -> ConnectionProblem.OUT_OF_TOKENS
            else -> ConnectionProblem.TOOL_NOT_CALLED
        }
        return if (problem == null) CheckResult(TOOLS, PASS) else CheckResult(TOOLS, FAIL, problem)
    }

    private fun isObject(json: String) = runCatching { LlmJson.parseToJsonElement(json.ifBlank { "{}" }) is JsonObject }.getOrDefault(false)

    private fun causes(error: Throwable) = generateSequence(error) { it.cause }.take(MAX_CAUSES)

    private fun isNetwork(error: Throwable): Boolean =
        causes(error).any { it is java.io.IOException || it is java.nio.channels.UnresolvedAddressException || isTimeout(it) }

    /** Ktor's request, connect and socket timeouts (`HttpRequestTimeoutException`, `ConnectTimeoutException`, …). */
    private fun isTimeout(error: Throwable): Boolean = causes(error).any { it.javaClass.name.endsWith("TimeoutException") }

    private const val MAX_CAUSES = 8
}

private const val HTTP_BAD_REQUEST = 400
private const val HTTP_FORBIDDEN = 403
private const val HTTP_NOT_FOUND = 404
private const val HTTP_METHOD_NOT_ALLOWED = 405
private const val HTTP_UNPROCESSABLE = 422

/** Reading a refusal's body for the connection test. */
object ConnectionErrors {
    /** Error codes that name a missing model whatever the message: OpenAI's and Azure's. */
    private val MODEL_CODES = Regex("""(?i)\b(model_not_found|DeploymentNotFound)\b""")

    /** Codes that mean "not found" of anything (Anthropic's `not_found_error`, Gemini's `NOT_FOUND`): a model only when the text says so. */
    private val NOT_FOUND_CODES = Regex("""(?i)\b(not_found_error|NOT_FOUND)\b""")

    /** A model or deployment said to be missing: "The model `x` does not exist", "model \"x\" not found", "x is not a valid model ID". */
    private val MODEL_WORDS = Regex(
        """(?i)\b(models?|deployments?)\b[^\n]{0,160}?\b(does not exist|doesn't exist|do not exist|not found|was not found|is not found)\b|""" +
            """\b(unknown|invalid|no such|not a valid) (model|deployment)\b|""" +
            // The other word order: "Not found the model x".
            """\bnot found the (model|deployment)\b""",
    )

    private val TOOL_WORDS = Regex("""(?i)\b(tools?|tool_choice|tool[ _]use|tool[ _]calling|functions?|function[ _]calling)\b""")

    private val MODEL_STATUSES = setOf(HTTP_BAD_REQUEST, HTTP_NOT_FOUND)
    private val TOOL_STATUSES = setOf(HTTP_BAD_REQUEST, HTTP_NOT_FOUND, HTTP_UNPROCESSABLE)
    private const val MAX_DETAIL = 200

    internal fun modelNotFound(status: Int, text: String): Boolean =
        status in MODEL_STATUSES && (MODEL_CODES.containsMatchIn(text) || MODEL_WORDS.containsMatchIn(text) || (NOT_FOUND_CODES.containsMatchIn(text) && "model" in text.lowercase()))

    /** Locus's own words for a model that is gone: [RetiredModelErrors]' and a deleted model file's ([LlmErrorText]). */
    private val GONE_WORDS = Regex("""\b(switched off [^\n]+ on \d|planned to switch off |This imported model was deleted)""")
    private val SAID_STATUS = Regex("""\bHTTP (\d{3})\b""")

    /** All of Anthropic's message for one; its code, which [modelNotFound] goes by, isn't in the text. */
    private val ONLY_NAMED = Regex("""\bHTTP 404: model: \S""")

    /**
     * Whether a failure's stored [message] says that the model it asked for isn't there: a provider's 400 or 404 about it, or
     * Locus's own words. For what keeps only the text of a failure, such as a scheduled task's last result.
     */
    fun saysModelGone(message: String): Boolean =
        GONE_WORDS.containsMatchIn(message) || ONLY_NAMED.containsMatchIn(message) || SAID_STATUS.find(message)?.groupValues?.get(1)?.toInt()?.let { modelNotFound(it, message) } == true

    /** A refusal of the request's tools: a 400, 404 (OpenRouter's "No endpoints found that support tool use") or 422 that names them. */
    internal fun toolsRefused(status: Int, text: String): Boolean = status in TOOL_STATUSES && TOOL_WORDS.containsMatchIn(text)

    /** The provider's message, cut to a line the screen can show. */
    fun short(message: String?): String? = message?.trim()?.takeIf { it.isNotEmpty() }?.let { if (it.length <= MAX_DETAIL) it else it.take(MAX_DETAIL) + "…" }
}
