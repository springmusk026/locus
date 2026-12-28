package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.GEMINI_BASE_URL
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.RequestFields
import dev.locus.core.model.TokenUsage
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Google's Gemini API in its own form, over raw HTTP + SSE: `POST {base}/models/{model}:streamGenerateContent?alt=sse`
 * with the key in `x-goog-api-key`, never in the URL (https://aistudio.google.com/api-reference/generate-content).
 * The interface only streams, so `generateContent` itself is never called.
 *
 * Over Gemini's OpenAI-compatible endpoint (which stays [ApiFormat.OPENAI_CHAT]) this adds the usage with cached and
 * thinking tokens ([GeminiErrors.usage]), replies replayed with their thought signatures exactly as received
 * ([GeminiContents]), thought summaries shown as reasoning, and `RetryInfo` waits on rate limits ([GeminiErrors]).
 * Gemini caches repeated prefixes by itself (implicit caching, https://aistudio.google.com/docs/caching.md?generate-content=true),
 * so a request carries no cache fields, except that a one-off request to a Gemini 4 model ([ChatRequest.cache] off, or
 * [ChatRequest.oneOff]) turns cache writes off with `cacheControl`, since Gemini 4 bills them and nothing reads that
 * write again; its usage carries the estimated writes ([GeminiCacheWrites]). Extra headers and the proxy come with [http]
 * (core/data `ProviderHttpClients`).
 */
class GeminiChatModel(
    private val http: HttpClient,
    private val config: ProviderConfig,
    private val apiKey: String?,
    /** Told each response's status and headers (rate limits, docs/design/usage-limits.md). */
    private val observer: ResponseObserver? = null,
    /** Reads attached files for the request; the app reads workspace files through the workspace (#597). */
    private val attachments: AttachmentReader = AttachmentReader.NoFollow,
    /** Fields the user added to the provider ([dev.locus.core.model.RequestFields], #898), merged into every request; checked before they get here. */
    private val fields: JsonObject = NO_FIELDS,
    /** Estimates each request's cache writes, by its clock ([GeminiCacheWrites]). */
    private val cacheWrites: GeminiCacheWrites = GeminiCacheWrites(),
) : ChatModel {

    override val format = ApiFormat.GEMINI

    private val model = config.model.trim().removePrefix("models/")
    private val base = config.baseUrl.trim().trimEnd('/').ifEmpty { GEMINI_BASE_URL }

    /** Google's own host: only there are Gemini 4's cache writes billed as [GeminiCacheWrites] says; a proxy gets neither the field nor the estimate. */
    private val google = GeminiCacheWrites.onGeminiApi(base)

    override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
        // The estimate goes by when the request is made, not when its reply ends.
        val at = cacheWrites.now()
        val retries = Retries(request)
        while (true) {
            var again = false
            val body = buildBody(request, retries.options)
            http.preparePost("$base/models/$model:streamGenerateContent?alt=sse") {
                if (!apiKey.isNullOrBlank()) header("x-goog-api-key", apiKey)
                contentType(ContentType.Application.Json)
                setBody(LlmJson.encodeToString(JsonObject.serializer(), body))
            }.execute { response ->
                observer?.seen(config.id, response.status.value) { response.headers[it] }
                val status = response.status.value
                if (status !in SUCCESS) {
                    val text = runCatching { response.bodyAsText() }.getOrDefault("")
                    if (status == BAD_REQUEST && retries.next(text)) {
                        again = true
                        return@execute
                    }
                    throw GeminiErrors.http(config.name, status, text.take(MAX_ERROR_BODY), response.retryAfterMs())
                }
                read(response, request) { if (google) cacheWrites.withEstimate(it, model, writesOff = retries.options.cacheOff, at = at) else it }
            }
            if (!again) break
        }
    }

    /** The reply's events, then the finished turn; a reply cut off or ended by a failure throws instead. */
    private suspend fun FlowCollector<ChatEvent>.read(response: HttpResponse, request: ChatRequest, withWrites: (TokenUsage) -> TokenUsage) {
        val acc = GeminiStream(config.name, CallIds.used(request.messages), withWrites, ReplyBilling(config))
        // A failure after a usage count (a finish reason that isn't a reply, an error object, a cut-off or a dropped
        // connection) reports the last count as the request's whole bill, which replaces its first report (#858).
        reportingBill(acc::bill) {
            response.forEachSseEvent { sse ->
                if (sse.data.isBlank()) return@forEachSseEvent
                acc.handle(sseJson(config.name, sse.data)).forEach { emit(it) }
            }
            // "Parse the entire request until the finish_reason is returned" (thought signatures guide): a body
            // that ends without one was cut off (docs/design/stream-timeouts.md).
            if (!acc.finished) throw streamCutOff(config.name, "a finishReason")
            acc.failure()?.let { throw it }
            emit(ChatEvent.Completed(acc.finish()))
        }
    }

    /** What a request leaves out after a 400 that names it, each at most once and remembered ([RejectedFields]). */
    internal data class Options(val level: String?, val thoughts: Boolean, val outputLimit: Boolean, val cacheOff: Boolean = false)

    private inner class Retries(request: ChatRequest) {
        var options = initialOptions(request)

        /** Whether [body] refuses something the next attempt leaves out; false: the error is what it is. */
        fun next(body: String): Boolean {
            val o = options
            options = when {
                // Then the writes are billed, and estimated as for any request (GeminiCacheWrites).
                o.cacheOff && refusesCacheControl(body) -> o.copy(cacheOff = false).also { RejectedFields.reject(config, RejectedFields.Field.CACHE_CONTROL) }
                o.level != null && refusesThinking(body) -> o.copy(level = null).also { reject("level:${o.level}") }
                o.thoughts && refusesThinking(body) -> o.copy(thoughts = false).also { reject(THOUGHTS) }
                o.outputLimit && refusesOutputLimit(body) -> o.copy(outputLimit = false).also { RejectedFields.reject(config, RejectedFields.Field.OUTPUT_LIMIT) }
                else -> return false
            }
            return true
        }

        private fun reject(detail: String) = RejectedFields.reject(config, RejectedFields.Field.REASONING, detail)
    }

    /**
     * The first attempt's options: thinking settings for a model not known to lack thinking, the effort's level
     * ([GeminiThinking.level]) unless refused lately, and the output limit unless refused lately. Cache writes go off
     * for [request] when it is a one-off (its [ChatRequest.cache] off, or [ChatRequest.oneOff]) to a Gemini 4 model,
     * unless `cacheControl` was refused lately; chats, agent runs and helpers keep them on.
     */
    internal fun initialOptions(request: ChatRequest? = null): Options {
        val oneOff = request != null && (!request.cache || request.oneOff)
        val thinks = CapabilityRules.of(format, config.baseUrl, model).reasoning != Support.NO
        val level = GeminiThinking.level(model, config.effort)?.takeIf { thinks && !RejectedFields.refused(config, RejectedFields.Field.REASONING, "level:$it") }
        return Options(
            level = level,
            thoughts = thinks && !RejectedFields.refused(config, RejectedFields.Field.REASONING, THOUGHTS),
            // A limit the user set always goes: left out, replies would be longer than they allowed with nothing said.
            // Locus's own doesn't go to an image model: "setting it can cause incomplete or failed requests"
            // (https://aistudio.google.com/docs/image-generation.md, read 2026-12-28).
            outputLimit = config.longestReply != null || !GeminiModels.drawsPictures(model) && !RejectedFields.refused(config, RejectedFields.Field.OUTPUT_LIMIT),
            cacheOff = oneOff && google && GeminiCacheWrites.isGemini4(model) && !RejectedFields.refused(config, RejectedFields.Field.CACHE_CONTROL),
        )
    }

    /**
     * The request body. Tools go in one `functionDeclarations` tool, sorted by name so the prefix stays the same,
     * with their JSON Schema in `parametersJsonSchema` ("Describes the parameters to the function in JSON Schema
     * format", API reference, `FunctionDeclaration`), which takes type lists with null and `anyOf` as they are,
     * where `parameters` takes Gemini's OpenAPI subset only. Refs are inlined ([ProviderSchemas.inlineRefs]):
     * the function-calling guide warns that recursive `$ref`s can make a declaration too complex to compile.
     * `cacheControl` goes at the top level ([GeminiCacheWrites]).
     */
    internal fun buildBody(request: ChatRequest, options: Options = initialOptions(request)): JsonObject = buildJsonObject {
        put("contents", GeminiContents.of(request.messages, attachments))
        if (request.system.isNotBlank()) {
            putJsonObject("systemInstruction") { putJsonArray("parts") { add(buildJsonObject { put("text", request.system) }) } }
        }
        if (request.tools.isNotEmpty()) {
            putJsonArray("tools") {
                add(
                    buildJsonObject {
                        put("functionDeclarations", JsonArray(request.tools.sortedBy { it.name }.map(::declaration)))
                    },
                )
            }
        }
        val thinking = GeminiThinking.config(model, options.level, options.thoughts, config.longestReply)
        if (options.outputLimit || thinking != null) {
            putJsonObject("generationConfig") {
                if (options.outputLimit) put("maxOutputTokens", config.outputLimit)
                thinking?.let { put("thinkingConfig", it) }
            }
        }
        if (options.cacheOff) putJsonObject("cacheControl") { put("mode", "OFF") }
    }.let { RequestFields.merge(it, fields) }

    private fun declaration(tool: dev.locus.core.model.ToolSpec) = buildJsonObject {
        put("name", tool.name)
        put("description", tool.description)
        put("parametersJsonSchema", ProviderSchemas.inlineRefs(tool.inputSchema))
    }

    private fun refusesThinking(body: String): Boolean =
        FieldRefusal.refuses(body, values = true) { THINKING_FIELD.containsMatchIn(it) } || THINKING_OFF.containsMatchIn(body)

    private fun refusesCacheControl(body: String): Boolean = FieldRefusal.refuses(body, values = true) { CACHE_CONTROL_FIELD.containsMatchIn(it) }

    /** Whether [body] refuses Locus's own output limit; one the user set is never left out, so the error is shown. */
    private fun refusesOutputLimit(body: String): Boolean = config.longestReply == null &&
        (FieldRefusal.refuses(body, values = true) { OUTPUT_FIELD.containsMatchIn(it) } || OUTPUT_RANGE.containsMatchIn(body))

    private companion object {
        val SUCCESS = 200..299
        const val BAD_REQUEST = 400
        const val MAX_ERROR_BODY = 2000
        const val THOUGHTS = "thoughts"

        /** The thinking settings by field name, in the REST (`thinkingLevel`) or proto (`thinking_level`) spelling. */
        val THINKING_FIELD = Regex("""thinking[ _]?(level|budget|config)|include[ _]?thoughts""", RegexOption.IGNORE_CASE)

        /**
         * A model without thinking, or one that can't stop thinking ("Budget 0 is invalid. This model only works in
         * thinking mode."), says so in words rather than naming a field.
         */
        val THINKING_OFF = Regex(
            """thinking (is )?not (enabled|supported)|does not support thinking|doesn't support thinking|only works in thinking mode""",
            RegexOption.IGNORE_CASE,
        )

        /** `cacheControl` in the REST or proto (`cache_control`) spelling, or a path into it (`cacheControl.mode`). */
        val CACHE_CONTROL_FIELD = Regex("""cache[ _]?control""", RegexOption.IGNORE_CASE)

        val OUTPUT_FIELD = Regex("""max_?output_?tokens""", RegexOption.IGNORE_CASE)

        /** The output limit over the model's maximum, worded as a range rather than a refused field. */
        val OUTPUT_RANGE = Regex("""max_?output_?tokens[^.]{0,80}(exceed|range|less than|at most|maximum)""", RegexOption.IGNORE_CASE)
    }
}
