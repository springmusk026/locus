package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.RequestFields
import dev.locus.core.model.Role
import io.ktor.client.HttpClient
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * OpenAI Chat Completions over raw HTTP + SSE. One adapter covers every server that speaks this
 * protocol (OpenAI, OpenRouter, Groq, Ollama, LM Studio, llama.cpp server, vLLM), so it sends only
 * fields they all accept: no `max_tokens` (renamed by OpenAI, unsupported elsewhere), and an effort
 * field only to the hosts documented to take it. `stream_options.include_usage` goes to every host, and
 * a server that rejects it gets the request once more without it.
 */
class OpenAiChatModel(
    private val http: HttpClient,
    private val config: ProviderConfig,
    private val apiKey: String?,
    /** Told each response's status and headers (rate limits, docs/design/usage-limits.md). */
    private val observer: ResponseObserver? = null,
    /** Reads attached files for the request; the app reads workspace files through the workspace (#597). */
    private val attachments: AttachmentReader = AttachmentReader.NoFollow,
    /** Fields the user added to the provider ([dev.locus.core.model.RequestFields], #898), merged into every request; checked before they get here. */
    private val fields: JsonObject = NO_FIELDS,
    /** Estimates Gemini 4's cache writes on Gemini's compatible endpoint, by its clock ([GeminiCacheWrites]). */
    private val cacheWrites: GeminiCacheWrites = GeminiCacheWrites(),
) : ChatModel {

    override val format = ApiFormat.OPENAI_CHAT

    /** The form this host and model want tool-call ids in; a call made elsewhere is sent in it ([WireIds], #526). */
    private val idRule = WireIds.chatRule(config.baseUrl, config.model)

    override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
        // Gemini 4's estimated writes go by when the request is made.
        val at = cacheWrites.now()
        val retries = Retries(request)
        while (true) {
            var again = false
            val wire = buildBody(retries.sending, retries.options())
            val strictSent = !retries.loose && StrictFallback.sent(wire)
            http.preparePost("${config.baseUrl.trimEnd('/')}/chat/completions") {
                ProviderAuth.apply(this, config.baseUrl, apiKey)
                contentType(ContentType.Application.Json)
                setBody(request.httpBody(wire))
            }.execute { response ->
                observer?.seen(config.id, response.status.value) { response.headers[it] }
                val status = response.status.value
                if (status == 400 || status == 422) {
                    val body = runCatching { response.bodyAsText() }.getOrDefault("")
                    if (retries.next(body, strictSent, reasoningSent = retries.withReasoning && ChatReasoning.sent(wire))) {
                        again = true
                        return@execute
                    }
                    // Still refused in the strict shape: say what it was, not only the provider's code.
                    if (EmptyContent.refuses(body)) throw EmptyContent.refused(config.name, status, body.take(2000))
                    throw httpError(config.name, status, body.take(2000), response.retryAfterMs())
                }
                response.throwIfFailed(config.name)
                if (retries.loose) emit(ChatEvent.StrictOff)
                val acc = StreamAccumulator(CallIds.used(request.messages), at)
                var done = false
                reportingBill(acc::bill) {
                    response.forEachSseEvent { sse ->
                        val data = sse.data.trim()
                        if (data == "[DONE]") done = true
                        if (data.isEmpty() || data == "[DONE]") return@forEachSseEvent
                        acc.handle(sseJson(config.name, data)).forEach { emit(it) }
                    }
                    // A complete reply ends with `[DONE]`, and its last choice chunk has a finish_reason; a body
                    // that ends with neither was cut off (docs/design/stream-timeouts.md, "Streams that end early").
                    if (!done && !acc.finished) throw streamCutOff(config.name, "its final event ([DONE] or a finish_reason)")
                    val turn = acc.finish()
                    emit(ChatEvent.Completed(if (retries.strictContent) turn.copy(strictContent = true) else turn))
                }
            }
            if (!again) break
        }
    }

    /**
     * What the next attempt leaves out or changes after a 400 or 422, each at most once. `stream_options.include_usage`
     * goes to every host, and a server that rejects it gets the request once more without it. A model that doesn't
     * reason (or not at this level) may refuse the effort field: once more without it, as the Responses adapter does
     * for its reasoning settings, but only for an error about the field itself (one that merely mentions reasoning,
     * a replayed item say, would fail again without it and cost a second request). The cache hints are documented
     * for their hosts, but a server behind them that refuses one gets the request without them: an uncached reply
     * beats a failed one. An empty message refused (#494): once more in the strict content shape ([EmptyContent]),
     * which the chat keeps from then on. Last, only an error none of these explains is put down to the strict
     * schemas ([StrictFallback]). Reasoning sent back (#527) that the server refuses goes the same way, checked before
     * the effort field, whose check also matches its name.
     *
     * Each drop needs an error that names the field as refused ([FieldRefusal]), not one that merely mentions it. A
     * refused usage option, effort level, cache hint or reasoning is remembered for this provider and model for half an
     * hour ([RejectedFields], #528), so later requests don't pay for the same refusal first.
     */
    private inner class Retries(private val request: ChatRequest) {
        private val level = effort()?.second.orEmpty()
        var withEffort = level.isNotEmpty() && !RejectedFields.refused(config, RejectedFields.Field.EFFORT, level)
        var withCache = cacheHints(request).any && !RejectedFields.refused(config, RejectedFields.Field.CACHE)
        var withUsage = !RejectedFields.refused(config, RejectedFields.Field.USAGE)
        var withReasoning = !RejectedFields.refused(config, RejectedFields.Field.REASONING_REPLAY)
        var sending = request
        var loose = false
        var strictContent = EmptyContent.strict(request.messages)

        /** Whether [body] names something the request can change, changed for the next attempt; false: it's the error it is. */
        fun next(body: String, strictSent: Boolean, reasoningSent: Boolean): Boolean = dropOptional(body, reasoningSent) || refusesFast(body) || reshape(body, strictSent)

        /** The strict content shape, or the request without strict schemas; false when [body] blames neither. */
        private fun reshape(body: String, strictSent: Boolean): Boolean {
            when {
                !strictContent && EmptyContent.refuses(body) -> strictContent = true
                strictSent && StrictFallback.refuses(body) -> {
                    sending = StrictFallback.loose(request)
                    loose = true
                }
                else -> return false
            }
            return true
        }

        /** Leaves out the optional field [body] refuses, remembered ([RejectedFields]); false when it names none. */
        private fun dropOptional(body: String, reasoningSent: Boolean): Boolean {
            when {
                withUsage && FieldRefusal.names(body, USAGE_FIELDS) -> withUsage = false.also { reject(RejectedFields.Field.USAGE) }
                reasoningSent && ChatReasoning.refuses(body) -> withReasoning = false.also { reject(RejectedFields.Field.REASONING_REPLAY) }
                // Not an error about reasoning sent back, whose field names start the same way.
                withEffort && refusesEffort(body) -> withEffort = false.also { reject(RejectedFields.Field.EFFORT, level) }
                withCache && FieldRefusal.names(body, CACHE_FIELDS) -> withCache = false.also { reject(RejectedFields.Field.CACHE) }
                else -> return false
            }
            return true
        }

        private fun refusesFast(body: String) = FastSpeed.sent(config, fields) && FastSpeed.refuses(config, body)

        private fun refusesEffort(body: String) = refusesReasoningField(body) && !ChatReasoning.named(body)

        private fun reject(field: RejectedFields.Field, detail: String = "") = RejectedFields.reject(config, field, detail)

        fun options() = WireOptions(withEffort, withCache, withUsage, strictContent, withReasoning)
    }

    /**
     * The effort to send and the field it goes in, or null for none: only to the hosts whose docs define
     * one ([dev.locus.core.model.Effort.CHAT_EFFORT_HOSTS]), for a model not known to lack reasoning, when
     * the provider (or the chat, or a side job) set a level; blank leaves the model's default.
     *
     * - OpenAI: `reasoning_effort`, "Currently supported values are `none`, `minimal`, `low`, `medium`,
     *   `high`, `xhigh`, and `max`. … Not all reasoning models support every value" (API reference).
     * - Gemini's OpenAI-compatible endpoint: `reasoning_effort` of `minimal`, `low`, `medium` or `high`
     *   (aistudio.google.com/docs/openai); higher levels are sent as `high`, `none` as `minimal`.
     * - OpenRouter: `reasoning: {effort}` ("max", "xhigh", "high", "medium", "low", "minimal" or "none";
     *   it maps a level a model lacks to the nearest one), per its reasoning tokens guide.
     */
    internal fun effort(): Pair<EffortField, String>? {
        val level = config.effort.trim().lowercase().takeIf { it.isNotEmpty() } ?: return null
        val host = dev.locus.core.model.Effort.chatEffortHost(config.baseUrl) ?: return null
        if (CapabilityRules.of(format, config.baseUrl, config.model).reasoning == Support.NO) return null
        return when (host) {
            "generativelanguage.googleapis.com" -> EffortField.REASONING_EFFORT to when (level) {
                "none", "minimal" -> "minimal"
                "low" -> "low"
                "medium" -> "medium"
                else -> "high"
            }
            "openrouter.ai" -> EffortField.REASONING_OBJECT to level
            else -> EffortField.REASONING_EFFORT to level
        }
    }

    internal enum class EffortField { REASONING_EFFORT, REASONING_OBJECT }

    /**
     * What a request adds for the provider's prompt cache, only where the host documents it
     * (docs/design/cost.md, "OpenRouter and Chat Completions caching"):
     *
     * - OpenRouter, `anthropic/` models: Claude is cached there only when the request marks it
     *   (openrouter.ai/docs/guides/best-practices/prompt-caching). Two breakpoints, as on Anthropic's own
     *   API: a content-part `cache_control` on the system message ends the frozen prefix (tools, then
     *   system), and the top-level `cache_control` puts the moving one on the last cacheable block, which
     *   "advances it forward as conversations grow". The top-level form rather than a marker on the last
     *   message, because that is often a tool result, whose `content` OpenRouter types as a plain string.
     *   Both keep the default 5-minute lifetime: OpenRouter's sticky routing ends "after 10 minutes of
     *   inactivity", so an hour-long entry would often sit on a provider the next request no longer
     *   reaches, and `cache_write_tokens` isn't split by lifetime, so a 2x write would be priced as 1.25x.
     *   Off for one-off requests ([ChatRequest.cache]), whose write would never be read.
     * - OpenRouter, every model: `session_id` = the chat's [ChatRequest.cacheKey]. With it, stickiness
     *   starts on the first successful request and keeps the chat on one upstream provider, whose cache the
     *   next request needs. No `provider.order`: "Sticky routing is not used when you specify a manual
     *   provider order". OpenAI, DeepSeek, Gemini, Grok and others cache automatically there: no markers.
     * - OpenAI's own API: `prompt_cache_key` (API reference: "Used by OpenAI to cache responses for
     *   similar requests to optimize your cache hit rates").
     * - Any other host (Groq, Ollama, LM Studio, vLLM, Gemini's endpoint): nothing, since an unknown
     *   field can be a 400 there.
     *
     * Every value is fixed per chat (the key comes from [PromptCacheKey]), so the bytes stay the same
     * from turn to turn.
     */
    /** Whether this host takes `max_completion_tokens`: OpenAI's own API, and an Azure OpenAI resource's v1 address. */
    private fun capsOutput(): Boolean =
        host() == "api.openai.com" || dev.locus.core.model.AzureEndpoint.parse(config.baseUrl)?.baseUrl == config.baseUrl.trim().trimEnd('/')

    /**
     * The output cap to send, or null for none, the default here: the user's Longest reply, on any host, and a test's own
     * cap ([ChatRequest.maxOutputTokens]) where [capsOutput]. A side job's small limit ([ProviderConfig.maxOutputTokens])
     * isn't one: these servers have never been sent it, and a model that thinks would use a title's up before the title.
     */
    private fun outputCap(request: ChatRequest): Int? {
        val asked = request.maxOutputTokens?.takeIf { capsOutput() }?.let { minOf(it, config.maxOutputTokens) }
        return listOfNotNull(asked, config.longestReply).minOrNull()
    }

    private fun host(): String? = runCatching { java.net.URI(config.baseUrl.trim()).host?.lowercase()?.removePrefix("www.") }.getOrNull()

    internal fun cacheHints(request: ChatRequest): CacheHints {
        val host = host()
        val key = request.cacheKey?.takeIf { it.isNotBlank() }
        return when (host) {
            "openrouter.ai" -> CacheHints(
                anthropicMarkers = request.cache && config.model.trim().lowercase().startsWith("anthropic/"),
                sessionId = key,
            )
            "api.openai.com" -> CacheHints(promptCacheKey = key)
            else -> CacheHints()
        }
    }

    internal data class CacheHints(
        /** Anthropic-style `cache_control`: on the system message, and at the top level for the conversation. */
        val anthropicMarkers: Boolean = false,
        /** OpenRouter's `session_id`, for sticky routing to one provider. */
        val sessionId: String? = null,
        /** OpenAI's `prompt_cache_key`. */
        val promptCacheKey: String? = null,
    ) {
        val any: Boolean get() = anthropicMarkers || sessionId != null || promptCacheKey != null
    }

    /** Which optional parts a request carries; each is on until a server refuses it ([Retries]). */
    internal data class WireOptions(
        val effort: Boolean = true,
        val cache: Boolean = true,
        val usage: Boolean = true,
        /** The strict content shape ([EmptyContent]); null: as the chat's turns say. */
        val strictContent: Boolean? = null,
        /** Reasoning sent back on earlier turns, where the host wants it ([ChatReasoning]). */
        val reasoning: Boolean = true,
    )

    internal fun buildBody(request: ChatRequest, options: WireOptions = WireOptions()): JsonObject = buildJsonObject {
        val withCache = options.cache
        val withEffort = options.effort
        val withUsage = options.usage
        val strictContent = options.strictContent ?: EmptyContent.strict(request.messages)
        val cache = if (withCache) cacheHints(request) else CacheHints()
        put("model", config.model.trim())
        put("stream", true)
        if (FastSpeed.sent(config, fields)) put("service_tier", "fast")
        // Usage in the stream is opt-in on OpenAI, and without it a server reports none (cost, budgets and Insights
        // show nothing): asked of every host. Gemini's endpoint, DeepSeek, Groq, OpenRouter, Ollama, vLLM and
        // llama.cpp take it; one that refuses it gets the request again without it (see [stream]).
        if (withUsage) putJsonObject("stream_options") { put("include_usage", true) }
        putJsonArray("messages") {
            if (request.system.isNotBlank()) {
                add(buildJsonObject {
                    put("role", "system")
                    if (cache.anthropicMarkers) {
                        // The frozen prefix's breakpoint, as a content part (OpenRouter's documented form).
                        putJsonArray("content") {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", request.system)
                                put("cache_control", EPHEMERAL)
                            })
                        }
                    } else {
                        put("content", request.system)
                    }
                })
            }
            toWireMessages(request.messages, strictContent, options.reasoning).forEach { add(it) }
        }
        if (request.tools.isNotEmpty()) {
            putJsonArray("tools") {
                request.tools.sortedBy { it.name }.forEach { tool ->
                    add(buildJsonObject {
                        put("type", "function")
                        putJsonObject("function") {
                            put("name", tool.name)
                            put("description", tool.description)
                            // Strict only for a chat created with it, on OpenAI's own API (StrictTools.openAi); gateways
                            // and Gemini's compatibility layer get the schema as before, cleaned for what they accept.
                            val strictSchema = if (host() == "api.openai.com") StrictTools.openAi(tool, config.model) else null
                            put("parameters", strictSchema ?: ProviderSchemas.forHost(host(), tool.inputSchema))
                            if (strictSchema != null) put("strict", true)
                        }
                    })
                }
            }
        }
        // The conversation's breakpoint, which the provider moves to the last cacheable block.
        if (cache.anthropicMarkers) put("cache_control", EPHEMERAL)
        cache.sessionId?.let { put("session_id", it) }
        cache.promptCacheKey?.let { put("prompt_cache_key", it) }
        // OpenAI's name for the cap (`max_tokens` is deprecated there), which Azure OpenAI's v1 API takes too; other
        // servers know `max_tokens`.
        outputCap(request)?.let { if (capsOutput()) put("max_completion_tokens", it) else put("max_tokens", it) }
        if (withEffort) {
            effort()?.let { (field, value) ->
                when (field) {
                    EffortField.REASONING_EFFORT -> put("reasoning_effort", value)
                    EffortField.REASONING_OBJECT -> putJsonObject("reasoning") { put("effort", value) }
                }
            }
        }
    }.let { RequestFields.merge(it, fields) }

    /**
     * The conversation as Chat Completions messages. Turns with nothing in them are left out and an empty tool
     * result says [EmptyContent.NO_OUTPUT] (#494). A tool-call-only turn has `content: null`, the spec's form,
     * which keeps stored chats byte for byte what they were; with [strictContent] (a provider refused an empty
     * message in this chat) it has `""`, and consecutive user messages are merged ([EmptyContent.mergeUsers]).
     */
    internal fun toWireMessages(messages: List<Message>, strictContent: Boolean = false, withReasoning: Boolean = true): List<JsonObject> = buildList {
        val reasoningFrom = if (withReasoning && ChatReasoning.replays(config.baseUrl)) ChatReasoning.source(config.baseUrl, config.model) else null
        // A tool message takes text only, so a step's tool images (view_image) follow its last tool message
        // as one user message (docs/design/view-image.md). Results that carry none add nothing.
        val pendingImages = mutableListOf<Part.ToolResult>()
        fun flushImages() {
            if (pendingImages.isEmpty()) return
            add(toolImagesMessage(pendingImages))
            pendingImages.clear()
        }
        for (message in EmptyContent.sendable(messages)) {
            if (message.role != Role.TOOL) flushImages()
            when (message.role) {
                Role.USER -> add(buildJsonObject {
                    put("role", "user")
                    if (message.attachments.isEmpty()) {
                        put("content", message.text)
                    } else {
                        putJsonArray("content") {
                            message.attachments.forEach { a ->
                                when (val p = payload(a, allowPdf = false, attachments)) {
                                    is AttachmentPayload.Image -> add(buildJsonObject {
                                        put("type", "image_url")
                                        putJsonObject("image_url") { put("url", "data:${p.mimeType};base64,${p.base64}") }
                                    })
                                    is AttachmentPayload.Audio -> {
                                        add(buildJsonObject { put("type", "text"); put("text", p.label) })
                                        add(buildJsonObject {
                                            put("type", "input_audio")
                                            putJsonObject("input_audio") { put("data", p.base64); put("format", p.type.format) }
                                        })
                                    }
                                    is AttachmentPayload.Pdf, is AttachmentPayload.Note -> add(buildJsonObject {
                                        put("type", "text")
                                        put("text", note(a))
                                    })
                                }
                            }
                            if (message.text.isNotBlank()) add(buildJsonObject { put("type", "text"); put("text", message.text) })
                        }
                    }
                })
                Role.ASSISTANT -> add(assistantMessage(message, strictContent, reasoningFrom))
                Role.TOOL -> message.toolResults.forEach { result ->
                    add(buildJsonObject {
                        put("role", "tool")
                        put("tool_call_id", WireIds.fit(result.callId, idRule))
                        put("content", if (result.isError) "ERROR: ${result.content}" else EmptyContent.toolOutput(result.content))
                    })
                    if (result.images.isNotEmpty()) pendingImages += result
                }
            }
        }
        flushImages()
    }.let { if (strictContent) EmptyContent.mergeUsers(it) else it }

    /**
     * One assistant turn: its text, or null (`""` in the strict shape) when it has none, and its calls. With the
     * reasoning it was written with when [reasoningFrom] (this host and model) wrote it and the host wants it back
     * ([ChatReasoning]).
     */
    private fun assistantMessage(message: Message, strictContent: Boolean, reasoningFrom: String?): JsonObject = buildJsonObject {
        val native = message.format == ApiFormat.OPENAI_CHAT
        val extras = callExtras(message)
        put("role", "assistant")
        if (native && reasoningFrom != null) ChatReasoning.replay(message.rawPayload, reasoningFrom)?.let { (field, value) -> put(field, value) }
        // Text before a call is sent as it was stored, whitespace too (Qwen's "\n\n" after its thinking), so
        // stored chats keep their bytes; the strict shape counts whitespace alone as no text.
        when {
            message.text.isNotBlank() || (message.text.isNotEmpty() && !strictContent) -> put("content", message.text)
            strictContent -> put("content", "")
            else -> put("content", JsonNull)
        }
        if (message.toolCalls.isNotEmpty()) {
            putJsonArray("tool_calls") {
                message.toolCalls.forEach { call ->
                    add(buildJsonObject {
                        put("id", WireIds.fit(call.id, idRule))
                        put("type", "function")
                        putJsonObject("function") {
                            put("name", call.name)
                            put("arguments", call.argumentsJson)
                        }
                        // Provider data the server attached to this call (Gemini's thought signature), sent back as received.
                        extras[call.id]?.let { put("extra_content", it) }
                    })
                }
            }
        }
    }

    /**
     * Each call's `extra_content`: as the server sent it for a turn of this format; for a reply from Gemini's own API
     * sent to its compatible endpoint, its thought signatures where that endpoint takes them; else none.
     */
    private fun callExtras(message: Message): Map<String, JsonObject> = when {
        message.format == ApiFormat.OPENAI_CHAT -> toolCallExtras(message.rawPayload)
        message.format == ApiFormat.GEMINI && host() == GEMINI_HOST -> GeminiWire.signatures(message).mapValues { (_, s) -> googleSignature(s) }
        else -> emptyMap()
    }

    /**
     * The user message that carries tool images: for each result, a short label naming the call and its
     * images, then the images as data URLs. A copy that's gone becomes a note.
     */
    private fun toolImagesMessage(results: List<Part.ToolResult>): JsonObject = buildJsonObject {
        put("role", "user")
        putJsonArray("content") {
            results.forEach { result ->
                add(buildJsonObject {
                    put("type", "text")
                    put("text", "Images from ${result.toolName} (call ${result.callId}): ${result.images.joinToString("; ") { toolImageLabel(it) }}")
                })
                result.images.forEach { a ->
                    when (val p = payload(a, allowPdf = false, attachments)) {
                        is AttachmentPayload.Image -> add(buildJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") {
                                put("url", "data:${p.mimeType};base64,${p.base64}")
                                put("detail", "auto")
                            }
                        })
                        is AttachmentPayload.Pdf, is AttachmentPayload.Audio, is AttachmentPayload.Note -> add(buildJsonObject { put("type", "text"); put("text", note(a)) })
                    }
                }
            }
        }
    }

    private inner class StreamAccumulator(
        /** The ids the chat's earlier calls have: a server that repeats one (or sends none) gets a fresh one ([CallIds]). */
        private val usedIds: Set<String> = emptySet(),
        /** When the request was made, for Gemini 4's estimated cache writes. */
        private val sentAt: Long = 0L,
    ) {
        /** Made-up ids of this reply: `call_<random>_<n>`, never the same in two replies (#521). */
        private val idPrefix = CallIds.replyPrefix()
        private val text = StringBuilder()
        private val reasoning = ChatReasoning.Collector()
        private val calls = sortedMapOf<Int, CallBuilder>()
        /** The builder the last index-less call delta went to, which the next one may continue. */
        private var unindexed: Int? = null
        private var finishReason: String? = null

        /** Whether a choice said why it finished: the reply is complete even if `[DONE]` never came. */
        val finished: Boolean get() = finishReason != null
        private var usage: JsonObject? = null

        /** Who answered and on which tier: a router's choice, or another model than the one asked for. */
        private val billing = ReplyBilling(config)

        fun handle(chunk: JsonObject): List<ChatEvent> {
            billing.seen(chunk.string("model"), chunk.string("service_tier"))
            (chunk["usage"] as? JsonObject)?.let { usage = it }
            (chunk["error"] as? JsonObject)?.let { error ->
                // OpenRouter sends errors that happen after the stream opened as a chunk with the HTTP code
                // it would have used (https://openrouter.ai/docs/api-reference/errors).
                val code = error.string("code")?.toIntOrNull()
                // Classified as that response would have been, with all it carries: the wait it asked for, the
                // provider's words in the user's language, and the body for Diagnostics.
                if (code != null) {
                    throw httpError(config.name, code, LlmJson.encodeToString(JsonObject.serializer(), JsonObject(mapOf("error" to error))))
                }
                throw streamError(config.name, error)
            }
            val choice = (chunk["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return emptyList()
            choice.string("finish_reason")?.let { finishReason = it }
            val delta = choice["delta"] as? JsonObject ?: return emptyList()
            val events = mutableListOf<ChatEvent>()
            delta.string("content")?.takeIf { it.isNotEmpty() }?.let {
                text.appendCapped(it, StreamLimits.Default.textChars, "a reply's text")
                events += ChatEvent.TextDelta(it)
            }
            ReplyPictureData.chat(delta).forEach {
                billing.picture()
                events += it
            }
            // Servers disagree on the reasoning field name; either is shown, and kept to send back where wanted (#527).
            reasoning.add(delta)?.let { events += ChatEvent.ReasoningDelta(it) }
            val deltas = delta["tool_calls"] as? JsonArray
            deltas?.forEachIndexed { position, element ->
                val call = element as? JsonObject ?: return@forEachIndexed
                val function = call["function"] as? JsonObject
                val id = call.string("id")?.takeIf { it.isNotEmpty() }
                val name = function?.string("name")?.takeIf { it.isNotEmpty() }
                val index = call.int("index") ?: unindexedSlot(position, deltas.size, id, name)
                val builder = calls.getOrPut(index) { CallBuilder("$idPrefix${calls.size}") }
                // The first id wins; one arriving after the call started under its fallback id is too late to use.
                if (id != null && !builder.idFromServer && builder.id.isEmpty()) {
                    builder.id = id
                    builder.idFromServer = true
                }
                (call["extra_content"] as? JsonObject)?.let { builder.extra = it }
                name?.let {
                    if (builder.name.isEmpty()) {
                        builder.name = it
                        // The id the finished turn will carry, so the started card and the call match.
                        if (builder.id.isEmpty()) builder.id = builder.fallbackId
                        events += ChatEvent.ToolCallStarted(builder.id, it)
                    }
                }
                function?.string("arguments")?.let { builder.arguments.appendCapped(it, StreamLimits.Default.toolArgsChars, "a tool call's arguments") }
            }
            return events
        }

        /**
         * Where a call delta without `index` goes. A chunk that lists several calls lists them by position,
         * as before. But some OpenAI-compatible servers send each complete call in its own chunk and leave
         * `index` out, where the position (0 every time) can't tell two calls apart: a lone delta continues
         * the call before it unless it brings a new id, or a name when that call already has one, and then
         * it starts the next call.
         */
        private fun unindexedSlot(position: Int, count: Int, id: String?, name: String?): Int {
            val previous = unindexed
            val last = previous?.let { calls[it] }
            val slot = when {
                count > 1 -> position
                previous != null && last != null && (id == null || !last.idFromServer || id == last.id) && (name == null || last.name.isEmpty()) -> previous
                else -> (calls.keys.maxOrNull() ?: -1) + 1
            }
            unindexed = slot
            return slot
        }

        fun finish(): AssistantTurn {
            val toolCalls = CallIds.unique(calls.values.map { call ->
                val args = call.arguments.toString().ifBlank { "{}" }
                val valid = runCatching { LlmJson.parseToJsonElement(args) is JsonObject }.getOrDefault(false)
                Part.ToolCall(
                    id = call.id.ifEmpty { call.fallbackId },
                    name = call.name,
                    argumentsJson = if (valid) args else buildJsonObject { put(INVALID_INPUT_KEY, args) }.toString(),
                )
            }, usedIds)
            return AssistantTurn(
                text = text.toString(),
                toolCalls = toolCalls,
                stopReason = when {
                    finishReason == "length" -> StopReason.MAX_TOKENS
                    finishReason == "content_filter" -> StopReason.REFUSAL
                    toolCalls.isNotEmpty() -> StopReason.TOOL_USE
                    // No finish_reason (a server that sent `[DONE]` without one) isn't a known clean stop.
                    finishReason == "stop" -> StopReason.END_TURN
                    else -> StopReason.OTHER
                },
                format = ApiFormat.OPENAI_CHAT,
                usage = billed(),
                servedModel = billing.servedModel,
                rawPayload = rawPayload(calls.values.mapIndexedNotNull { i, call -> call.extra?.let { toolCalls[i].id to it } }),
            )
        }

        /** The last usage chunk's counts. Gemini's compatible endpoint reports no cache writes; Gemini 4's are estimated there (GeminiCacheWrites). */
        private fun billed(): dev.locus.core.model.TokenUsage? = usage?.let { u -> billing.mark(cacheWrites.forCompatible(tokenUsage(u), u, config.baseUrl, config.model, sentAt), u) }

        /**
         * The request's bill when it fails after a usage chunk came ([reportingBill], #858): an error chunk with or after
         * it, a stream cut off or dropped after it. "If the stream is interrupted, you may not receive the final usage
         * chunk" (API reference): without one, nothing is reported and the attempt is estimated. Some servers send running counts on every chunk: one
         * that came before the reply's finish_reason is partial.
         */
        fun bill(): ChatEvent.UsageSoFar? = billed()?.let { ChatEvent.UsageSoFar(it, final = true, servedModel = billing.servedModel, partial = !finished) }

        /** What the turn keeps for its next requests: the calls' `extra_content`, and reasoning to send back. Null for neither. */
        private fun rawPayload(extras: List<Pair<String, JsonObject>>): String? {
            val kept = if (ChatReasoning.replays(config.baseUrl)) reasoning.payload(ChatReasoning.source(config.baseUrl, config.model)) else null
            if (extras.isEmpty() && kept == null) return null
            return buildJsonObject {
                if (extras.isNotEmpty()) put(EXTRAS_KEY, JsonObject(extras.toMap()))
                kept?.let { put(ChatReasoning.KEY, it) }
            }.toString()
        }
    }

    /** [fallbackId]: the id the call gets when the server sends none, `call_<random>_<n>` in arrival order. */
    private class CallBuilder(val fallbackId: String) {
        var id = ""
        /** Whether [id] came from the server rather than [fallbackId]; only then can a different one mean a new call. */
        var idFromServer = false
        var name = ""
        val arguments = StringBuilder()
        var extra: JsonObject? = null
    }

    internal companion object {
        private const val GEMINI_HOST = "generativelanguage.googleapis.com"

        /** `extra_content` as Gemini's compatible endpoint sends and takes a call's thought signature. */
        private fun googleSignature(signature: String) = buildJsonObject { putJsonObject("google") { put("thought_signature", signature) } }

        /** In [Message.rawPayload] for this format: tool call id → the server's `extra_content` for it. */
        const val EXTRAS_KEY = "tool_call_extra_content"

        /** Error text that names the usage option, for the one retry without it. */
        private val USAGE_FIELDS = listOf("stream_options", "include_usage")

        /** Anthropic's default 5-minute cache lifetime. */
        private val EPHEMERAL = JsonObject(mapOf("type" to kotlinx.serialization.json.JsonPrimitive("ephemeral")))

        /** Error text that names a cache hint, for the one retry without them. */
        private val CACHE_FIELDS = listOf("cache_control", "session_id", "prompt_cache_key")

        /**
         * OpenAI counts `completion_tokens_details.reasoning_tokens` inside `completion_tokens`, but some
         * compatible servers leave hidden reasoning out of `completion_tokens` while `total_tokens` still
         * has it. Output is therefore the largest of the three readings, so thinking is never dropped.
         *
         * Cache counts come from `prompt_tokens_details`: `cached_tokens` (read) and `cache_write_tokens`
         * (written), which both OpenAI and OpenRouter report; OpenRouter reports writes "only … for models with
         * explicit caching and cache write pricing" (Claude), and normalises Claude's usage into this shape, so a
         * Claude chat through OpenRouter shows its reads and writes on receipts and in Insights. `prompt_tokens`
         * is taken as the whole prompt, cached parts included, as OpenAI defines it; OpenRouter's own example
         * (`cached_tokens` 10,318 of `prompt_tokens` 10,339) reads the same way.
         */
        fun tokenUsage(u: JsonObject): dev.locus.core.model.TokenUsage {
            val input = u.int("prompt_tokens") ?: 0
            val completion = u.int("completion_tokens") ?: 0
            val details = u["completion_tokens_details"] as? JsonObject
            val reasoning = details?.int("reasoning_tokens") ?: 0
            val fromTotal = u.int("total_tokens")?.let { it - input } ?: 0
            return dev.locus.core.model.TokenUsage(
                input = input,
                output = maxOf(completion, reasoning, fromTotal),
                cacheRead = (u["prompt_tokens_details"] as? JsonObject)?.int("cached_tokens") ?: 0,
                // OpenAI ("The unadjusted number of prompt tokens written to cache", API reference) and OpenRouter.
                cacheWrite = (u["prompt_tokens_details"] as? JsonObject)?.int("cache_write_tokens") ?: 0,
                reasoning = reasoning,
                // "Tokens generated by the model for image output" (https://openrouter.ai/openapi.json, read 2027-01-01).
                imageOutput = details?.int("image_tokens")?.takeIf { it > 0 },
                // "Audio input tokens present in the prompt" (OpenAI's API reference), which OpenRouter reports too.
                audioInput = (u["prompt_tokens_details"] as? JsonObject)?.int("audio_tokens")?.takeIf { it > 0 },
            )
        }

        fun toolCallExtras(raw: String?): Map<String, JsonObject> {
            val obj = raw?.let { runCatching { LlmJson.parseToJsonElement(it) as? JsonObject }.getOrNull() } ?: return emptyMap()
            return (obj[EXTRAS_KEY] as? JsonObject)?.mapNotNull { (k, v) -> (v as? JsonObject)?.let { k to it } }?.toMap().orEmpty()
        }
    }
}
