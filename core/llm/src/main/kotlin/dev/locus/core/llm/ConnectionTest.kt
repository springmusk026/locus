package dev.locus.core.llm

import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** What a connection test checks, in the order a reply depends on them. */
enum class ConnectionCheck {
    /** The address answers and takes the key, and the model is there. */
    CONNECTION,

    /** The reply comes back as a stream and ends properly. */
    STREAMING,

    /** The reply reports the tokens it used, so Locus can count costs. */
    USAGE,

    /** The model calls a tool it was given, with readable arguments. */
    TOOLS,
}

/** How one check went. SKIPPED: it couldn't run because the request failed first. */
enum class CheckOutcome { PASS, FAIL, SKIPPED }

/** Why a check failed, for the plain-language line the screen shows. */
enum class ConnectionProblem {
    /** 401 or 403, or the provider's own "key isn't valid" ([LlmFailure.AUTH]). */
    WRONG_KEY,

    /** Something answered, but not at an API path: a 404 that doesn't name the model. */
    WRONG_URL,

    /** Nothing answered: the name didn't resolve, or the connection was refused or dropped. */
    UNREACHABLE,

    /** No answer within the test's time limit. */
    TIMEOUT,

    /** The model (or Azure deployment) isn't there: `model_not_found`, `DeploymentNotFound`, "model … does not exist". */
    MODEL_NOT_FOUND,

    /** Out of credit or quota ([LlmFailure.QUOTA]). */
    QUOTA,

    /** Rate limited right now ([LlmFailure.RATE_LIMIT]). */
    RATE_LIMITED,

    /** Any other refusal; the check carries the status and the provider's short message. */
    OTHER,

    /** The stream started and stopped before its end. */
    CUT_OFF,

    /** A body came back that wasn't a stream (a JSON reply or a web page where events should be). */
    NOT_STREAMED,

    /** The reply reported no input tokens. */
    NO_USAGE,

    /** The provider refused the request because it carried tools. */
    TOOLS_UNSUPPORTED,

    /** The model answered in text instead of calling the tool. */
    TOOL_NOT_CALLED,

    /** The model called the tool, but its arguments weren't a JSON object. */
    TOOL_ARGS_INVALID,

    /** The model ran out of the test's small output allowance (often by thinking) before calling the tool. */
    OUT_OF_TOKENS,
}

/**
 * One check's result. [status] and [detail] (the provider's short message) come with [ConnectionProblem.OTHER] and
 * the connection failures that have them; [usage] with a passed [ConnectionCheck.USAGE].
 */
data class CheckResult(
    val check: ConnectionCheck,
    val outcome: CheckOutcome,
    val problem: ConnectionProblem? = null,
    val status: Int? = null,
    val detail: String? = null,
    val usage: TokenUsage? = null,
)

/** A connection test's result: one [CheckResult] per [ConnectionCheck], in order. */
data class ConnectionReport(val checks: List<CheckResult>) {
    val passed: Boolean get() = checks.all { it.outcome == CheckOutcome.PASS }

    fun of(check: ConnectionCheck): CheckResult? = checks.firstOrNull { it.check == check }
}

/**
 * Settings → Models → a provider → Test connection: one small streaming request through the provider's own
 * [ChatModel] (its adapter, key and network settings), asking the model to call a trivial tool once. What came back
 * says whether the address and key work, whether the reply streams, whether usage is reported and whether the model
 * calls tools ([ConnectionVerdict]). The request isn't cached ([ChatRequest.cache] off) and its output is capped
 * ([configFor]); the user's effort setting is kept. Cancellation is rethrown, never reported as a result.
 */
object ConnectionTest {
    /** The test's tool, and the value the model is asked to pass in its one argument. */
    const val TOOL_NAME = "ping"
    const val TOOL_ARGUMENT = "echo"
    const val ECHO = "ok"

    /** How long the whole test may take before it counts as [ConnectionProblem.TIMEOUT]. */
    const val TIMEOUT_MS = 30_000L

    /** The output cap: room for a tool call after a little thinking, and only a few tokens' cost. */
    const val MAX_OUTPUT_TOKENS = 1_024

    private val schema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject(TOOL_ARGUMENT) {
                put("type", "string")
                put("description", "Pass \"$ECHO\".")
            }
        }
        putJsonArray("required") { add(TOOL_ARGUMENT) }
    }

    /** The one request the test sends. */
    val request = ChatRequest(
        system = "You are checking that a connection works. Call the $TOOL_NAME tool once with $TOOL_ARGUMENT set to \"$ECHO\". Write nothing else.",
        messages = listOf(Message("connection-test", "connection-test", Role.USER, listOf(Part.Text("Call $TOOL_NAME with $TOOL_ARGUMENT \"$ECHO\".")), 0)),
        tools = listOf(ToolSpec(TOOL_NAME, "Answers pong. Call it once with $TOOL_ARGUMENT set to \"$ECHO\".", schema)),
        cache = false,
        // Chat Completions sends no cap unless asked (OpenAiChatModel): without one a reasoning model runs on.
        maxOutputTokens = MAX_OUTPUT_TOKENS,
    )

    /** [config] as the test sends it: its output capped at [MAX_OUTPUT_TOKENS], everything else (effort too) as saved. */
    fun configFor(config: ProviderConfig): ProviderConfig = config.copy(maxOutputTokens = minOf(config.maxOutputTokens, MAX_OUTPUT_TOKENS))

    /** Sends [request] through [model] and reports what came back. */
    suspend fun run(model: ChatModel, timeoutMs: Long = TIMEOUT_MS): ConnectionReport {
        var started = false
        var turn: AssistantTurn? = null
        val outcome = runCatching {
            withTimeoutOrNull(timeoutMs) {
                model.stream(request).collect { event ->
                    started = true
                    if (event is ChatEvent.Completed) turn = event.turn
                }
                true
            }
        }
        // The caller's cancellation (a closed sheet, a cancelled job) ends the test; it's not a result.
        outcome.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        val failure = outcome.exceptionOrNull() ?: ConnectionTimeout().takeIf { outcome.getOrNull() == null }
        return if (failure != null) ConnectionVerdict.failed(failure, started) else ConnectionVerdict.completed(turn)
    }
}

/** The test ran out of time; never thrown out of [ConnectionTest.run]. */
internal class ConnectionTimeout : Exception("The connection test timed out.")
