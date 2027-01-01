package dev.locus.core.llm

import dev.locus.core.model.AnthropicCloud
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.RequestFields
import dev.locus.core.model.Role
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Anthropic Messages API over raw HTTP + SSE.
 *
 * Request shape follows the `2026-10-21` API version: no sampling parameters, adaptive thinking,
 * `output_config.effort`, and `eager_input_streaming` on every client tool. Assistant turns are
 * stored as the exact content blocks received (thinking blocks and signatures included) and
 * replayed unchanged, which the API requires for reasoning continuity.
 */
class AnthropicChatModel(
    private val http: HttpClient,
    private val config: ProviderConfig,
    private val apiKey: String,
    /** Told each response's status and headers (rate limits, docs/design/usage-limits.md). */
    private val observer: ResponseObserver? = null,
    /** Reads attached files for the request; the app reads workspace files through the workspace (#597). */
    private val attachments: AttachmentReader = AttachmentReader.NoFollow,
    /** Fields the user added to the provider ([dev.locus.core.model.RequestFields], #898), merged into every request; checked before they get here. */
    private val fields: JsonObject = NO_FIELDS,
) : ChatModel {

    override val format = ApiFormat.ANTHROPIC_MESSAGES

    /** Claude on Amazon Bedrock or Google Vertex AI ([AnthropicCloud]), or null for Anthropic's API and other hosts. */
    private val cloud = AnthropicCloud.parse(config.baseUrl)

    /** The model id as the host takes it (`anthropic.claude-opus-5-5` on Bedrock, `claude-haiku-4-5@20251001` on Vertex). */
    private val wireModel = config.model.trim()

    /** The Claude API's id for [wireModel], which the capability tables below are keyed on. */
    private val model = if (cloud != null) AnthropicCloud.canonicalModel(wireModel) else wireModel

    /** [model] as the thinking tables have it: in the cloud also without a version or date ([AnthropicCloud.apiModel]). */
    private val thinkingModel = if (cloud != null) AnthropicCloud.apiModel(wireModel) else model
    private val firstParty = config.baseUrl.trimEnd('/').equals(DEFAULT_BASE_URL, ignoreCase = true)

    override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
        // Capabilities come from the Models API when it answers (once per model per process).
        if (firstParty) AnthropicCapabilities.ensure(http, config.baseUrl, apiKey, model)
        // Per-message effort (MidChatEffort): the plan says what this chat's earlier requests sent.
        var plan = midChatPlan(request)
        // Strict schemas the provider refused: the request once more without them (StrictFallback).
        var sending = request
        var loose = false
        // Vertex refused a minted token (401): one more try with a new one, never two.
        var reauthorized = false
        // Thinking blocks bound to another prefix (ThinkingBinding): where the chat's markers say to start, one rung up per refusal.
        var rung = ThinkingBinding.start(request.messages, wireModel)
        while (true) {
            val perMessage = plan?.takeIf { it.any }
            val body = buildBody(sending, plan, rung)
            val refusable = Refusable(
                perMessage != null, !loose && StrictFallback.sent(body), reauthorized, rung, ThinkingBinding.mayRefuse(sending.messages, rung),
                probing = !firstParty && rung == ThinkingBinding.Rung.SETTING && rung != ThinkingBinding.start(request.messages, wireModel),
                thinking = "thinking" in body && !thinkingRefused() && (cloud != null || thinkingModel in ChosenThinking.MODELS),
                fast = FastSpeed.sent(config, fields),
            )
            var retry = Retry.NONE
            val text = LlmJson.encodeToString(JsonObject.serializer(), body)
            // Bedrock signs these exact bytes (SigV4) for the model's endpoint; Vertex mints or reuses an OAuth token.
            val cloudHeaders = cloud?.let { AnthropicCloudAuth.headers(http, it, apiKey, text.toByteArray(), model = wireModel) }
            http.preparePost(cloud?.let { AnthropicCloudAuth.url(it, wireModel) } ?: "${config.baseUrl.trimEnd('/')}/v1/messages") {
                messageHeaders(cloudHeaders, betas(sending, perMessage != null, rung))
                contentType(ContentType.Application.Json)
                setBody(text)
            }.execute { response ->
                observer?.seen(config.id, response.status.value) { response.headers[it] }
                retry = retryFor(response, refusable)
                if (retry != Retry.NONE) return@execute
                AnthropicFailures.throwIfFailed(response, wireModel, cloud)
                if (loose) emit(ChatEvent.StrictOff)
                val acc = StreamAccumulator(ReplyBilling(config))
                // Once message_delta gave the stop reason, a failure (the reply discarded or over the window, an
                // error event, the connection lost) reports the whole bill first (#858).
                reportingBill(acc::bill) {
                    response.forEachSseEvent { sse ->
                        if (sse.data.isBlank()) return@forEachSseEvent
                        acc.handle(sseJson("Anthropic", sse.data))?.let { emit(it) }
                    }
                    // Streams that end early (docs/design/stream-timeouts.md): partial text, a tool call's half-sent
                    // input and output tokens that only message_delta reports would otherwise pass as a reply.
                    if (!acc.finished) throw streamCutOff("Anthropic", "its final event (message_stop)")
                    emit(ChatEvent.Completed(completed(acc, sending, body, plan, rung)))
                }
            }
            when (retry) {
                Retry.TOKEN -> {
                    cloud?.let { AnthropicCloudAuth.invalidate(it, apiKey, cloudHeaders) }
                    reauthorized = true
                }
                Retry.LOOSE -> {
                    sending = StrictFallback.loose(request)
                    loose = true
                }
                Retry.OLD_WAY -> plan = null
                Retry.UNASKED -> RejectedFields.reject(config, RejectedFields.Field.REASONING)
                // FastSpeed remembers it, so the next body goes without `speed`.
                Retry.NORMAL_SPEED -> Unit
                Retry.CLIMB -> rung = checkNotNull(rung.next)
                Retry.NONE -> break
            }
        }
    }

    /** The betas [sending] needs, in the order they've always gone; the binding setting's last ([ThinkingBinding]). */
    private fun betas(sending: ChatRequest, perMessage: Boolean, rung: ThinkingBinding.Rung): List<String> = buildList {
        // A `fallback` block in the history needs the beta on any model (AnthropicHistory.hasFallback).
        if (firstParty && (supportsDefaultFallback() || AnthropicHistory.hasFallback(sending.messages))) add(BETA_SERVER_FALLBACK)
        if (supportsCompaction()) add(BETA_COMPACTION)
        if (taskBudgetFor(sending) != null) add(BETA_TASK_BUDGETS)
        if (perMessage) add(MidChatEffort.ANTHROPIC_BETA)
        if (rung == ThinkingBinding.Rung.SETTING) add(ThinkingBinding.BETA)
    }

    /**
     * [acc]'s turn for the request [sent] (as [body]), with what it records for later requests: the effort, the found
     * tools ([FrozenTools]) and a thinking recovery ([ThinkingBinding]). A reply that filled the window, or one whose
     * stop reason means it's discarded ([AnthropicFailures.discarded]), is thrown instead; both were billed in full, and
     * [reportingBill] reports their final usage first ([StreamAccumulator.bill]).
     */
    private fun completed(
        acc: StreamAccumulator,
        sent: ChatRequest,
        body: JsonObject,
        plan: MidChatEffort.Plan?,
        rung: ThinkingBinding.Rung,
    ): AssistantTurn {
        val turn = acc.overflow()?.let { throw it } ?: acc.finish()
        AnthropicFailures.discarded(acc.stopReason, turn.toolCalls.isNotEmpty(), wireModel, ownApi = firstParty || cloud != null)?.let { throw it }
        val recorded = if (recordsEffort()) turn.copy(turnEffort = Part.TurnEffort(config.effort, plan?.topLevel ?: config.effort)) else turn
        return recorded.copy(
            foundTools = FrozenTools.recorded(sent, turn.rawPayload, body),
            thinkingDropped = ThinkingBinding.marker(sent.messages, wireModel, rung),
            turnThinking = if (asksToThink()) ChosenThinking.record(sent.messages, wireModel, "thinking" in body) else null,
        )
    }

    /** What [stream] sends once more after a refusal: nothing, with a new token, without strict schemas, the old way, without `thinking`, at the normal speed, or a rung up. */
    private enum class Retry { NONE, TOKEN, LOOSE, OLD_WAY, UNASKED, NORMAL_SPEED, CLIMB }

    /**
     * What a request may be refused for, so its 400 is worth reading: per-message effort ([perMessage]), strict
     * schemas ([strictSent]), thinking blocks bound to another prefix ([binding], on [rung]). [reauthorized]: a new
     * Vertex token was already tried. [probing]: a host other than Anthropic's own gets the binding setting for the
     * first time in this chat, and may refuse it or its beta in words of its own. [thinking]: the request has a `thinking`
     * the model or its cloud could refuse. [fast]: it asks for fast mode, which has a rate limit of its own.
     */
    private class Refusable(
        val perMessage: Boolean,
        val strictSent: Boolean,
        val reauthorized: Boolean,
        val rung: ThinkingBinding.Rung,
        val binding: Boolean,
        val probing: Boolean,
        val thinking: Boolean,
        val fast: Boolean,
    ) {
        /** Whether a 400 may be about one of them, so its body is read. */
        val any: Boolean get() = perMessage || strictSent || binding || thinking || fast
    }

    /**
     * Whether [response] calls for the request once more ([Retry]), else [Retry.NONE] for the caller to read or fail on.
     * A 401 on Vertex with a service-account key, once (already [Refusable.reauthorized]): a new token. A 400 for bound
     * thinking blocks: the next rung, and the error on the last. That one is checked first, since its message can name
     * tools and schemas. A 400 for per-message effort (no beta here, a model without it): the old way, and the old way
     * for this provider from now on. A 400 for strict schemas: without them. Any other 400 of those requests is thrown
     * here, its body read, exactly as it would have been without the read.
     */
    private suspend fun retryFor(response: HttpResponse, r: Refusable): Retry {
        val status = response.status.value
        val refusal = if (r.any && status == 400) runCatching { response.bodyAsText() }.getOrDefault("") else null
        return when {
            !r.reauthorized && staleToken(status) -> Retry.TOKEN
            // "If you'd prefer to fall back to standard speed rather than wait for fast mode capacity" (FastSpeed).
            r.fast && status in NO_ROOM -> Retry.NORMAL_SPEED.also { FastSpeed.rest(config) }
            refusal == null -> Retry.NONE
            r.fast && FastSpeed.refuses(config, refusal) -> Retry.NORMAL_SPEED
            else -> refusalRetry(refusal, r) ?: throw AnthropicFailures.http(400, refusal.take(2000), response.retryAfterMs(), wireModel, cloud)
        }
    }

    /** What a read 400 ([refusal]) calls for; null when it's the error. Bound thinking on the last rung is the error too. */
    private fun refusalRetry(refusal: String, r: Refusable): Retry? = when {
        r.binding && ThinkingBinding.refuses(refusal, r.rung) -> Retry.CLIMB.takeIf { r.rung.next != null }
        r.probing && !ContextOverflow.matches(null, refusal) -> Retry.CLIMB
        r.thinking && ChosenThinking.refuses(refusal) -> Retry.UNASKED
        r.perMessage && refusesPerMessageEffort(refusal) -> Retry.OLD_WAY.also { MidChatEffort.reject(config) }
        r.strictSent && StrictFallback.refuses(refusal) -> Retry.LOOSE
        else -> null
    }

    /** A 401 that may only mean the minted Vertex token went stale (revoked, or the key disabled): worth a new token. */
    private fun staleToken(status: Int) = status == HTTP_UNAUTHORIZED && cloud != null && AnthropicCloudAuth.mintsTokens(cloud, apiKey)

    /** The key (or [cloudHeaders] on Bedrock and Vertex), the API version and the betas; Vertex takes the version in the body. */
    private fun HttpRequestBuilder.messageHeaders(cloudHeaders: Map<String, String>?, betas: List<String>) {
        if (cloudHeaders == null) header("x-api-key", apiKey) else cloudHeaders.forEach { (k, v) -> header(k, v) }
        if (cloud !is AnthropicCloud.Vertex) header("anthropic-version", API_VERSION)
        if (betas.isNotEmpty()) header("anthropic-beta", betas.joinToString(","))
    }

    /**
     * This request's per-message effort plan, or null for the old request (top-level effort only): a model
     * the per-message effort page lists, on Anthropic's own API, not refused since the app started.
     */
    internal fun midChatPlan(request: ChatRequest): MidChatEffort.Plan? =
        if (supportsEffort() && MidChatEffort.available(config)) {
            MidChatEffort.plan(request.messages, format, config.effort, MidChatEffort.modelDefault(config), resetsAfter = ::hasServerCompaction)
        } else {
            null
        }

    /** Turns on a model with per-message effort record their level, so later requests rebuild this one. */
    private fun recordsEffort() = supportsEffort() && MidChatEffort.documented(format, config.baseUrl, model)

    /** A server-side compaction in this turn: the API drops everything before it, effort changes included. */
    private fun hasServerCompaction(message: Message): Boolean {
        val raw = message.rawPayload?.takeIf { message.format == format && "compaction" in it } ?: return false
        return runCatching { LlmJson.parseToJsonElement(raw).jsonArray }.getOrNull()
            ?.any { (it as? JsonObject)?.string("type") == "compaction" } == true
    }

    internal fun buildBody(
        request: ChatRequest,
        plan: MidChatEffort.Plan? = null,
        rung: ThinkingBinding.Rung = ThinkingBinding.start(request.messages, wireModel),
    ): JsonObject = buildJsonObject {
        // Vertex names the model in the URL and takes the API version in the body.
        if (cloud is AnthropicCloud.Vertex) put("anthropic_version", API_VERSION) else put("model", wireModel)
        put("max_tokens", config.outputLimit)
        put("stream", true)
        if (FastSpeed.sent(config, fields)) put("speed", "fast")
        // Prompt caching (see the companion's CACHE notes): one breakpoint ends the frozen prefix
        // (tools + system) and is kept for an hour; one ends the conversation so far and moves forward
        // every turn, kept for an hour in a main chat ([ChatRequest.longCache]) and 5 minutes otherwise.
        // The prefix always comes first, so a longer lifetime never follows a shorter one.
        val cache = request.cache
        val hasSystem = request.system.isNotBlank()
        if (hasSystem) {
            if (cache) {
                putJsonArray("system") { add(withCacheBreakpoint(textBlock(request.system), prefixCacheControl)) }
            } else {
                put("system", request.system)
            }
        }
        val search = toolSearchFor(request)
        // Thinking blocks a recovery left out (ThinkingBinding), `fallback` blocks off Anthropic's own API, and tool
        // search blocks in a request without tool search (#804) aren't sent.
        val history = AnthropicHistory.forWire(request.messages, ThinkingBinding.stripBefore(request.messages, rung), !firstParty, dropToolSearch = !search)
        val messages = toWireMessages(history, plan?.changes.orEmpty(), plan?.pending)
        put("messages", if (cache) withCacheBreakpointOnLastMessage(messages, messageCacheControl(request)) else messages)
        if (request.tools.isNotEmpty()) {
            // Strict tool use for a chat created with it, on Anthropic's own API and a model that has it (StrictTools).
            // Without a system prompt, the frozen prefix ends at the last tool loaded up front instead.
            val lastControl = prefixCacheControl.takeIf { cache && !hasSystem }
            put("tools", AnthropicTools.of(request, search, strictModel = firstParty && StrictTools.anthropicModel(model), lastControl))
        }
        ThinkingBinding.thinking(showsThinking() || (asksToThink() && ChosenThinking.on(request, wireModel, level = config.effort.isNotBlank())), rung)?.let { put("thinking", it) }
        // With per-message effort the top-level value stays what the chat's requests have carried (MidChatEffort).
        val effort = (plan?.topLevel ?: config.effort).takeIf { supportsEffort() && it.isNotBlank() }
        val taskBudget = taskBudgetFor(request)
        if (effort != null || taskBudget != null) {
            putJsonObject("output_config") {
                effort?.let { put("effort", it) }
                // Only `total`: the server keeps the countdown across the requests of one turn, and a
                // `remaining` that changes per request would miss the prompt cache.
                taskBudget?.let { total -> putJsonObject("task_budget") { put("type", "tokens"); put("total", total) } }
            }
        }
        if (firstParty && supportsDefaultFallback()) put("fallbacks", "default")
        // Server-side compaction: near the context limit the API summarises earlier turns into a
        // `compaction` block, which comes back in rawPayload and is replayed like any other block.
        if (supportsCompaction()) {
            putJsonObject("context_management") {
                putJsonArray("edits") {
                    add(
                        buildJsonObject {
                            put("type", "compact_20260112")
                            // Below the model's price step, so no request is billed at the long-context rate.
                            compactionTrigger(model)?.let { value -> putJsonObject("trigger") { put("type", "input_tokens"); put("value", value) } }
                        },
                    )
                }
            }
        }
    }.let { RequestFields.merge(it, fields) }

    /**
     * Whether this request uses Anthropic's server-side tool search: the chat has deferred tools, the
     * model is one the tool search docs list, and it's Anthropic's own API (gateways may not know the
     * tool type). Fixed per chat and model, so the request shape never changes between turns.
     */
    internal fun toolSearchFor(request: ChatRequest): Boolean =
        firstParty && request.deferredTools.isNotEmpty() && TOOL_SEARCH_MODEL_PREFIXES.any { model.startsWith(it) }

    /**
     * The wire `messages`: consecutive turns of one role merged, as the API requires. [changes] and
     * [pending] are per-message effort changes ([MidChatEffort.Plan]): an effort-only `system` message
     * right before the assistant message at that index, and one at the end. That is after the user turn
     * that asked for the reply, where "Claude's reply to that turn uses the new level", and it never
     * splits a user turn (tool results and the words typed during a run stay in one).
     */
    internal fun toWireMessages(messages: List<Message>, changes: Map<Int, String> = emptyMap(), pending: String? = null): JsonArray {
        val wire = mutableListOf<Pair<String, MutableList<JsonElement>>>()
        fun append(role: String, blocks: List<JsonElement>) {
            if (blocks.isEmpty()) return
            val last = wire.lastOrNull()
            if (last != null && last.first == role) last.second += blocks else wire += role to blocks.toMutableList()
        }
        val efforts = mutableMapOf<Int, String>()
        fun effortChange(level: String) {
            efforts[wire.size] = level
            wire += SYSTEM_ROLE to mutableListOf()
        }
        for ((index, message) in messages.withIndex()) {
            changes[index]?.let(::effortChange)
            when (message.role) {
                // A blank text block is refused ("text content blocks must contain non-whitespace text"), so none is sent (#494).
                Role.USER -> append("user", message.attachments.map(::attachmentBlock) + message.parts.filterIsInstance<Part.Text>().filter { it.text.isNotBlank() }.map { textBlock(it.text) })
                Role.TOOL -> append("user", message.toolResults.map { result ->
                    buildJsonObject {
                        put("type", "tool_result")
                        put("tool_use_id", WireIds.anthropic(result.callId))
                        // An empty error result (a tool that failed with no message) is refused, and a blank text block
                        // always is: "(no output)" instead, as the other adapters send (#526). An empty ordinary result
                        // is accepted and goes as it always did, so stored chats keep their bytes.
                        val text = if (result.isError || result.images.isNotEmpty()) EmptyContent.toolOutput(result.content) else result.content
                        if (result.images.isEmpty()) {
                            put("content", text)
                        } else {
                            // view_image: the text, then the images, as one tool_result (docs/design/view-image.md).
                            putJsonArray("content") {
                                add(textBlock(text))
                                result.images.forEach { add(attachmentBlock(it)) }
                            }
                        }
                        if (result.isError) put("is_error", true)
                    }
                })
                Role.ASSISTANT -> {
                    val raw = message.rawPayload
                    if (message.format == ApiFormat.ANTHROPIC_MESSAGES && raw != null) {
                        append("assistant", WireIds.anthropicBlocks(LlmJson.parseToJsonElement(raw).jsonArray))
                    } else {
                        append("assistant", buildList {
                            if (message.text.isNotBlank()) add(textBlock(message.text))
                            message.toolCalls.forEach { call ->
                                add(buildJsonObject {
                                    put("type", "tool_use")
                                    put("id", WireIds.anthropic(call.id))
                                    put("name", call.name)
                                    put("input", parseObjectOrEmpty(call.argumentsJson))
                                })
                            }
                        })
                    }
                }
            }
        }
        pending?.let(::effortChange)
        return buildJsonArray {
            wire.forEachIndexed { i, (role, blocks) ->
                add(buildJsonObject {
                    put("role", role)
                    put("content", JsonArray(blocks))
                    // {"role": "system", "content": [], "output_config": {"effort": …}} (per-message effort docs).
                    efforts[i]?.let { level -> putJsonObject("output_config") { put("effort", level) } }
                })
            }
        }
    }

    /**
     * Marks the last block of the last message that can carry `cache_control`, walking back over
     * blocks the API won't cache (thinking, empty text, server-side markers). Earlier messages lose
     * their marker on the next turn; the API still finds the entry they wrote within its lookback.
     */
    internal fun withCacheBreakpointOnLastMessage(messages: JsonArray, control: JsonObject = EPHEMERAL): JsonArray {
        // A trailing effort-only system message renders nothing; the breakpoint goes on the turn before it
        // ("Append the system message after the breakpoint", mid-conversation system messages docs).
        val at = messages.indexOfLast { (it as? JsonObject)?.string("role") != SYSTEM_ROLE }
        if (at < 0) return messages
        val last = messages[at].jsonObject
        val content = last["content"] as? JsonArray ?: return messages
        val index = content.indexOfLast { block -> (block as? JsonObject)?.let(::isCacheable) == true }
        if (index < 0) return messages
        val marked = JsonArray(content.mapIndexed { i, block -> if (i == index) withCacheBreakpoint(block.jsonObject, control) else block })
        return JsonArray(messages.mapIndexed { i, m -> if (i == at) JsonObject(last + ("content" to marked)) else m })
    }

    /**
     * A 400 about per-message effort: without the beta, "messages.N.output_config: Extra inputs are not
     * permitted"; on a model without it, "output_config.effort requires a model that supports per-turn
     * effort" (per-message effort docs, Errors). Anything else is an ordinary failure.
     */
    internal fun refusesPerMessageEffort(body: String): Boolean =
        MidChatEffort.ANTHROPIC_BETA in body || "per-turn effort" in body || PER_MESSAGE_OUTPUT_CONFIG.containsMatchIn(body)

    private fun isCacheable(block: JsonObject): Boolean = when (block.string("type")) {
        "text" -> !block.string("text").isNullOrEmpty()
        "image", "document", "tool_use", "tool_result" -> true
        else -> false
    }

    private fun withCacheBreakpoint(block: JsonObject, control: JsonObject = EPHEMERAL) = JsonObject(block + ("cache_control" to control))

    /**
     * The frozen prefix's breakpoint: one hour on Anthropic's own API, the default 5 minutes
     * elsewhere. A gateway that speaks this format may not know the `ttl` field, and an unknown field
     * can be a 400, so only the first-party API gets it.
     */
    private val prefixCacheControl: JsonObject get() = if (firstParty) EPHEMERAL_1H else EPHEMERAL

    /**
     * The conversation's breakpoint: an hour for a main chat on Anthropic's own API, whose user pauses
     * between turns, the default 5 minutes for everything else (helpers, side jobs, compaction summaries,
     * gateways). See the companion's CACHE notes.
     */
    private fun messageCacheControl(request: ChatRequest): JsonObject = if (firstParty && request.longCache) EPHEMERAL_1H else EPHEMERAL

    // Images and PDFs go before the text, as the API docs recommend.
    private fun attachmentBlock(a: Part.Attachment): JsonObject = when (val p = payload(a, allowPdf = true, attachments)) {
        is AttachmentPayload.Image -> buildJsonObject {
            put("type", "image")
            putJsonObject("source") { put("type", "base64"); put("media_type", p.mimeType); put("data", p.base64) }
        }
        is AttachmentPayload.Pdf -> buildJsonObject {
            put("type", "document")
            putJsonObject("source") { put("type", "base64"); put("media_type", "application/pdf"); put("data", p.base64) }
        }
        is AttachmentPayload.Note -> textBlock(p.text)
        // Never: Anthropic has no audio block, so its recordings are held back (AudioInput.route).
        is AttachmentPayload.Audio -> textBlock(note(a))
    }

    private fun textBlock(text: String) = buildJsonObject {
        put("type", "text")
        put("text", text)
    }

    // Capability tables from the Claude API docs (bundled claude-api skill, cached 2026-10-06).
    // Unknown model IDs get the conservative request: no betas, no effort.
    // Bedrock and Vertex get no beta features their pages don't list (server compaction).
    private fun showsThinking() = thinkingModel in THINKS_BY_DEFAULT_MODELS && (cloud == null || !thinkingRefused())

    /** Whether the model thinks only when asked, on a host documented to take that. Not other hosts, which may not know the field. */
    private fun asksToThink() = supportsEffort() && !thinkingRefused() &&
        (if (cloud is AnthropicCloud.Bedrock) thinkingModel in ChosenThinking.BEDROCK_MODELS else (firstParty || cloud != null) && thinkingModel in ChosenThinking.MODELS)
    private fun thinkingRefused() = RejectedFields.refused(config, RejectedFields.Field.REASONING)
    private fun supportsDefaultFallback() = DEFAULT_FALLBACK_MODELS.any { model == it }
    private fun supportsEffort() = EFFORT_MODEL_PREFIXES.any { model.startsWith(it) }
    private fun supportsCompaction() = compactsOnServer(model, config.baseUrl)

    /** The task budget to send, or null: first-party API, a model the docs list, and at least the documented minimum. */
    internal fun taskBudgetFor(request: ChatRequest): Long? =
        request.taskBudget?.takeIf { firstParty && it >= MIN_TASK_BUDGET && TASK_BUDGET_MODELS.any { m -> model == m } }

    private inner class StreamAccumulator(private val billing: ReplyBilling) {
        private val blocks = sortedMapOf<Int, BlockBuilder>()

        /** The reply's stop reason as sent, null until `message_delta` has one ([AnthropicFailures.discarded]). */
        var stopReason: String? = null
            private set
        private var stopDetails: JsonObject? = null
        private var usage: JsonObject? = null

        /**
         * Whether the message ended: `message_stop`, or the `message_delta` with its stop reason, which comes
         * after every content block has closed and carries the final output count. A server that leaves out
         * only the closing `message_stop` has still sent the whole reply.
         */
        var finished = false
            private set

        /** Anthropic reports input in message_start and the running output count in message_delta. */
        private fun mergeUsage(u: JsonObject?) {
            if (u == null) return
            usage = JsonObject((usage ?: JsonObject(emptyMap())) + u.filterValues { it !is kotlinx.serialization.json.JsonNull })
            billing.seen(null, servedTier(u))
        }

        /** [u]'s counts with what their price needs: the tier, and the asked model when another one answered. */
        private fun billed(u: JsonObject) = billing.mark(usageOf(u), u)

        fun handle(event: JsonObject): ChatEvent? {
            when (event.string("type")) {
                "message_start" -> {
                    val message = event["message"] as? JsonObject
                    billing.seen(message?.string("model"), null)
                    mergeUsage(message?.get("usage") as? JsonObject)
                    // The input is billed from here on, even if the stream breaks before the end (#529).
                    return usage?.let { ChatEvent.UsageSoFar(billed(it)) }
                }
                "content_block_start" -> {
                    val index = event.int("index") ?: return null
                    val block = event["content_block"]?.jsonObject ?: return null
                    val builder = BlockBuilder(block)
                    blocks[index] = builder
                    when (builder.type) {
                        "tool_use" -> return ChatEvent.ToolCallStarted(block.string("id").orEmpty(), block.string("name").orEmpty())
                        // Opus 5.6 and Sonnet 5.6 send the summary only once the thinking is over: the time runs from here.
                        "thinking", "redacted_thinking" -> return ChatEvent.ReasoningDelta("")
                    }
                }
                // A block that never closes is half a call when the reply stops for another reason (AnthropicHistory.replyBlocks).
                "content_block_stop" -> blocks[event.int("index") ?: return null]?.closed = true
                "content_block_delta" -> {
                    val builder = blocks[event.int("index") ?: return null] ?: return null
                    val delta = event["delta"]?.jsonObject ?: return null
                    when (delta.string("type")) {
                        "text_delta" -> delta.string("text")?.let {
                            builder.text.appendCapped(it, StreamLimits.Default.textChars, "a text block")
                            return ChatEvent.TextDelta(it)
                        }
                        "thinking_delta" -> delta.string("thinking")?.let {
                            builder.thinking.appendCapped(it, StreamLimits.Default.textChars, "a thinking block")
                            if (it.isNotEmpty()) return ChatEvent.ReasoningDelta(it)
                        }
                        "signature_delta" -> delta.string("signature")?.let { builder.signature.appendCapped(it, StreamLimits.Default.textChars, "a thinking signature") }
                        "input_json_delta" -> delta.string("partial_json")?.let { builder.inputJson.appendCapped(it, StreamLimits.Default.toolArgsChars, "a tool call's arguments") }
                        // Other block types (compaction, …): keep every streamed string field so the
                        // block is replayed complete.
                        else -> delta.forEach { (k, v) -> if (k != "type") (v as? JsonPrimitive)?.takeIf { it.isString }?.let { builder.extra.getOrPut(k) { StringBuilder() }.appendCapped(it.content, StreamLimits.Default.textChars, "a content block") } }
                    }
                }
                "message_delta" -> {
                    val delta = event["delta"]?.jsonObject
                    delta?.string("stop_reason")?.let {
                        stopReason = it
                        finished = true
                    }
                    (delta?.get("stop_details") as? JsonObject)?.let { stopDetails = it }
                    mergeUsage(event["usage"] as? JsonObject)
                }
                "message_stop" -> finished = true
                "error" -> {
                    val error = event["error"]?.jsonObject
                    val type = error?.string("type").orEmpty()
                    throw LlmException(
                        "Anthropic stream error ($type): ${error?.string("message").orEmpty()}",
                        retryable = type in RETRYABLE_ERROR_TYPES,
                        kind = when {
                            ContextOverflow.matches(type, error?.string("message")) -> LlmFailure.CONTEXT_OVERFLOW
                            else -> when (type) {
                            "overloaded_error" -> LlmFailure.OVERLOADED
                            "rate_limit_error" -> LlmFailure.RATE_LIMIT
                            "api_error" -> LlmFailure.TRANSIENT
                            "billing_error" -> LlmFailure.QUOTA
                            "authentication_error", "permission_error" -> LlmFailure.AUTH
                            else -> LlmFailure.OTHER
                            }
                        },
                    )
                }
            }
            return null
        }

        /**
         * The reply filled the context window: not a reply cut off by the output limit, which asking to go on would only
         * hit again, but the overflow a "prompt is too long" error is, so the agent compacts and sends the step again.
         * What streamed is dropped, as when a stream fails with that error (its cost is counted, #529). Null otherwise.
         */
        fun overflow(): LlmException? = if (stopReason != CONTEXT_WINDOW_EXCEEDED) null else LlmException(
            "Anthropic stopped the reply because the conversation filled the model's context window ($CONTEXT_WINDOW_EXCEEDED).",
            kind = LlmFailure.CONTEXT_OVERFLOW,
            errorCode = CONTEXT_WINDOW_EXCEEDED,
        )

        /**
         * The request's whole bill once the reply ended (`message_delta` gave its stop reason), as a failure after it
         * reports it ([reportingBill], #858): the final usage, a server-side summary, who served the reply and the
         * attempts that declined before it, as the turn would have them. Null before: `message_start`'s report and what
         * streamed are all that's known then.
         */
        fun bill(): ChatEvent.UsageSoFar? {
            if (stopReason == null) return null
            val turn = finish()
            return turn.usage?.let { ChatEvent.UsageSoFar(it, final = true, turn.servedModel, turn.declinedAttempts) }
        }

        /** Whether the output limit ended the reply inside a tool call ([AssistantTurn.callCutOff]). */
        private fun callCutOff(): Boolean = stopReason == "max_tokens" && blocks.values.lastOrNull()?.let { it.type == "tool_use" && !it.closed } == true

        fun finish(): AssistantTurn {
            // Open calls of a reply that didn't stop for them, and what a mid-stream fallback declined, aren't kept.
            val finalBlocks = AnthropicHistory.replyBlocks(blocks.values.map { it.build() to it.closed }, stopReason)
            val toolCalls = finalBlocks.filter { it.string("type") == "tool_use" }.map { block ->
                Part.ToolCall(
                    id = block.string("id").orEmpty(),
                    name = block.string("name").orEmpty(),
                    argumentsJson = block["input"]?.toString() ?: "{}",
                )
            }
            val text = finalBlocks.filter { it.string("type") == "text" }.joinToString("") { it.string("text").orEmpty() }
            return AssistantTurn(
                text = text,
                toolCalls = toolCalls,
                stopReason = when (stopReason) {
                    "end_turn", "stop_sequence" -> StopReason.END_TURN
                    "tool_use" -> StopReason.TOOL_USE
                    "max_tokens" -> StopReason.MAX_TOKENS
                    "refusal" -> StopReason.REFUSAL
                    "pause_turn" -> StopReason.PAUSE_TURN
                    else -> StopReason.OTHER
                },
                format = ApiFormat.ANTHROPIC_MESSAGES,
                rawPayload = JsonArray(finalBlocks).toString(),
                // Anthropic bills thinking as output: `output_tokens` already includes it ([usageOf] reads how much).
                // Top-level usage covers only the attempt that produced the turn (server-side fallback included);
                // a server-side summary written on the way is billed in `usage.iterations` only.
                usage = usage?.let(::billed)?.let { u -> compaction?.let { u.copy(serverCompaction = it) } ?: u },
                refusalDetail = stopDetails?.let { details ->
                    listOfNotNull(details.string("category"), details.string("explanation")).joinToString(": ").ifEmpty { null }
                },
                servedModel = served?.model ?: billing.servedModel,
                declinedAttempts = declined(blocks.values.map { it.build() }),
                callCutOff = callCutOff(),
            )
        }

        /**
         * The server-side compaction this request ran, from `usage.iterations`: "The top-level `input_tokens`
         * and `output_tokens` do not include compaction iteration usage … To calculate total tokens consumed
         * and billed for a request, sum across all entries in the `usage.iterations` array" (threshold
         * compaction docs, read 2026-11-06). An entry appears "only when a new compaction is triggered during
         * the request"; re-applying an earlier compaction block costs nothing. Null when none ran.
         */
        private val compaction: dev.locus.core.model.TokenUsage?
            get() = attempts.filter { it.type == "compaction" }.map { it.usage }.reduceOrNull { a, b ->
                dev.locus.core.model.TokenUsage(
                    a.input + b.input, a.output + b.output, a.cacheRead + b.cacheRead, a.cacheWrite + b.cacheWrite,
                    a.reasoning + b.reasoning, a.cacheWrite1h + b.cacheWrite1h,
                )
            }

        /** A server-side fallback's attempts, from `usage.iterations` (message_delta has the final list). */
        private val attempts: List<Attempt>
            get() = (usage?.get("iterations") as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::Attempt) }

        /**
         * The attempt that produced the turn when a fallback model ran: the `fallback_message` entry (sticky
         * turns have one too, without a `fallback` block). Null: the requested model answered.
         */
        private val served: Attempt? get() = attempts.lastOrNull { it.type == "fallback_message" && it.model != null }

        /**
         * Billed attempts other than [served]: one that produced output before declining (mid-stream), or one
         * that declined before any output in a billed category, named by its `fallback` block's trigger.
         */
        private fun declined(blocks: List<JsonObject>): List<AttemptUsage> {
            val all = attempts
            val produced = all.lastOrNull { it.type == "fallback_message" && it.model != null } ?: return emptyList()
            val categories = blocks.filter { it.string("type") == "fallback" }
                .mapNotNull { b -> (b["from"] as? JsonObject)?.string("model")?.let { it to (b["trigger"] as? JsonObject)?.string("category") } }
                .toMap()
            return all.filter { it !== produced && it.model != null }
                .filter { a -> a.usage.output > 0 || categories[a.model] in BILLED_REFUSAL_CATEGORIES }
                .map { AttemptUsage(it.model!!, it.usage) }
        }
    }

    /** One entry of `usage.iterations`: an attempt's type, model and own token counts. */
    private class Attempt(entry: JsonObject) {
        val type = entry.string("type")
        val model = entry.string("model")
        val usage = usageOf(entry)
    }

    private class BlockBuilder(private val start: JsonObject) {
        val type = start.string("type")

        /** Whether its `content_block_stop` came. */
        var closed = false
        val text = StringBuilder()
        val thinking = StringBuilder()
        val signature = StringBuilder()
        val inputJson = StringBuilder()
        val extra = linkedMapOf<String, StringBuilder>()

        fun build(): JsonObject = when (type) {
            "text" -> JsonObject(start + ("text" to JsonPrimitive(start.string("text").orEmpty() + text)))
            "thinking" -> JsonObject(
                start + mapOf(
                    "thinking" to JsonPrimitive(start.string("thinking").orEmpty() + thinking),
                    "signature" to JsonPrimitive(start.string("signature").orEmpty() + signature),
                ),
            )
            // Eager input streaming means the API no longer validates tool input; an unparseable
            // input is kept as {} here and reported back to the model as INVALID_JSON by the agent.
            // The tool search's own call streams its query the same way; it's replayed, never run here.
            "tool_use", "server_tool_use" -> JsonObject(start + ("input" to parseInput()))
            else -> if (extra.isEmpty()) start else JsonObject(start + extra.mapValues { (k, v) -> JsonPrimitive(start.string(k).orEmpty() + v) })
        }

        private fun parseInput(): JsonElement {
            val raw = inputJson.toString()
            if (raw.isBlank()) return start["input"] ?: JsonObject(emptyMap())
            return runCatching { LlmJson.parseToJsonElement(raw) as JsonObject }.getOrElse {
                JsonObject(mapOf(INVALID_INPUT_KEY to JsonPrimitive(raw)))
            }
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.anthropic.com"

        /** The stop reason of a reply that filled the context window: overflow, not the output limit ([StreamAccumulator.finish]). */
        const val CONTEXT_WINDOW_EXCEEDED = "model_context_window_exceeded"

        private const val HTTP_UNAUTHORIZED = 401

        /** Too many requests, and overloaded. */
        private val NO_ROOM = setOf(429, 529)

        /**
         * Whether [model] at [baseUrl] compacts long chats itself (server-side), so Locus needn't: never on Bedrock or
         * Vertex ([AnthropicCloud]), whose pages don't list server-side compaction, so the agent compacts on the phone there.
         */
        fun compactsOnServer(model: String, baseUrl: String) = AnthropicCloud.parse(baseUrl) == null && AnthropicCapabilities.compaction(model)

        /**
         * The server-side compaction `trigger` for [model], or null for the API's default (150,000): below
         * the model's documented price step ([dev.locus.core.model.PriceSteps]), 90,000 on Claude Haiku 5.5.
         * From the documented table only, never the downloaded catalogue, so it's a pure function of the
         * model and every request of a chat sends the same `context_management` (a prompt-affecting
         * parameter: the cache diagnostics docs list it with `tool_choice`, `thinking` and `output_config`).
         */
        fun compactionTrigger(model: String): Int? = dev.locus.core.model.PriceSteps.documented(model)?.let(dev.locus.core.model.PriceSteps::compactBelow)

        const val API_VERSION = "2026-10-21"

        private const val SYSTEM_ROLE = "system"
        private val PER_MESSAGE_OUTPUT_CONFIG = Regex("messages\\.\\d+\\.output_config")

        /**
         * Prompt caching (https://platform.claude.com/docs/en/build-with-claude/prompt-caching):
         * explicit block-level breakpoints rather than the top-level automatic `cache_control`,
         * because the legacy Bedrock integration rejects the top-level field with a 400 and
         * Anthropic-compatible gateways are more likely to know the long-standing block form. Two of
         * the four allowed breakpoints are used.
         *
         * Lifetimes (read 2026-11-06): the frozen prefix (tools + system) is written with `ttl: "1h"`.
         * The moving message breakpoint is too in a main chat ([ChatRequest.longCache]): on a phone the
         * gaps between turns often pass 5 minutes (the user reads, approves a call, answers ask_user), and
         * each such gap rewrote the whole conversation. Anthropic's cost guide: "use the 1-hour cache
         * duration once about 1 turn in 20 follows a pause between 5 minutes and an hour"; "at 1 turn in
         * 10 the 5-minute setting cost 54% more"; break-even "about 1 turn in 30" on Sonnet and Opus 5.5.
         * Helpers, side jobs and summaries run in short bursts and keep the default 5 minutes. A 1-hour
         * write costs 2x base input instead of 1.25x; a read costs 0.1x (0.05x on Opus 5.5 and Sonnet 5.5,
         * 0.025x on Fable 5.1) and refreshes either lifetime. "Cache entries with longer TTL must appear
         * before shorter TTLs": the prefix always comes before the messages, so the order holds. A read of
         * an entry written with the other lifetime still hits ("A request that reads an entry cached with a
         * 5-minute TTL restarts its 5-minute lifetime, even if the request now sets "ttl": "1h""), so
         * switching costs no miss. No beta header is needed, and the pricing table lists a 1-hour write
         * price for every model. Prompts under the per-model minimum (512 to 4,096 tokens) are simply not
         * cached; the API returns no error.
         */
        private val EPHEMERAL = JsonObject(mapOf("type" to JsonPrimitive("ephemeral")))
        private val EPHEMERAL_1H = JsonObject(mapOf("type" to JsonPrimitive("ephemeral"), "ttl" to JsonPrimitive("1h")))
        private const val BETA_SERVER_FALLBACK = "server-side-fallback-2026-07-01"
        private const val BETA_COMPACTION = "compact-2026-01-12"

        /**
         * Task budgets (https://platform.claude.com/docs/en/build-with-claude/task-budgets, beta): an
         * advisory token budget for one agentic turn that the model paces itself against. The API
         * rejects a `total` under 20,000 with a 400.
         */
        private const val BETA_TASK_BUDGETS = "task-budgets-2026-03-13"
        const val MIN_TASK_BUDGET = 20_000L

        /**
         * Models the task-budgets page lists (read 2026-10-31; Opus 5.6 and Fable 5.2 added from
         * https://platform.claude.com/docs/en/build-with-claude/task-budgets, read 2026-12-22), less Claude Sonnet 5.5,
         * Sonnet 5.6 and the Mythos models. The Sonnet 5.5 migration guide says not to use a task budget on interactive
         * sessions (the countdown after each tool result can make it read the user's words as an injection). The page
         * lists Sonnet 5.6 as supported, but that advice wasn't re-confirmed for 5.6, so it is left out as 5.5 is. The
         * Mythos models are limited to Project Glasswing. Matched exactly; unknown ids get none.
         */
        private val TASK_BUDGET_MODELS = listOf(
            "claude-opus-5-6", "claude-fable-5-2", "claude-fable-5-1", "claude-fable-5", "claude-opus-5-5", "claude-opus-5", "claude-haiku-5-5", "claude-opus-4-8", "claude-opus-4-7",
        )

        /**
         * Models that think when a request has no `thinking`, and leave the text of it out unless asked. For these,
         * `adaptive` is the same as no field, for behaviour and caching, and `display` changes only what is returned,
         * not the answer, the bill or the signature (https://platform.claude.com/docs/en/build-with-claude/thinking/reference/configuration,
         * read 2026-12-23), on Bedrock and Vertex too. Opus 4.8 and earlier are left out: there the field turns thinking
         * on ([ChosenThinking]). Matched exactly.
         */
        private val THINKS_BY_DEFAULT_MODELS = listOf(
            "claude-opus-5-6", "claude-sonnet-5-6", "claude-fable-5-2", "claude-mythos-5-2", "claude-haiku-5-5",
            "claude-fable-5-1", "claude-mythos-5-1", "claude-fable-5", "claude-mythos-5", "claude-opus-5-5", "claude-sonnet-5-5",
            "claude-opus-5", "claude-sonnet-5",
        )

        /**
         * Matched exactly. Opus 5.6, Sonnet 5.6 and Fable 5.2 added from
         * https://platform.claude.com/docs/en/build-with-claude/refusals-and-fallback/server-side-fallback, read 2026-12-22.
         */
        private val DEFAULT_FALLBACK_MODELS = listOf(
            "claude-opus-5-6", "claude-sonnet-5-6", "claude-fable-5-2", "claude-fable-5-1", "claude-opus-5-5", "claude-opus-5", "claude-sonnet-5-5",
        )
        private val EFFORT_MODEL_PREFIXES = listOf(
            "claude-fable-5", "claude-mythos-5", "claude-opus-5", "claude-opus-4-8", "claude-opus-4-7", "claude-opus-4-6",
            "claude-sonnet-5", "claude-sonnet-4-6", "claude-haiku-5",
        )
        private val RETRYABLE_ERROR_TYPES = setOf("overloaded_error", "api_error", "rate_limit_error")

        /**
         * Server-side tool search (https://platform.claude.com/docs/en/agents-and-tools/tool-use/tool-search-tool,
         * read 2026-11-01): stable, no beta header. BM25 because Locus's own find_tools is BM25 too and the
         * model writes natural-language queries for it.
         */
        const val TOOL_SEARCH_TYPE = "tool_search_tool_bm25_20251119"
        const val TOOL_SEARCH_NAME = "tool_search_tool_bm25"

        /** The tool search docs' model table (2026-11-01); Opus 4.1 and earlier don't support it. */
        private val TOOL_SEARCH_MODEL_PREFIXES = listOf(
            "claude-fable-5", "claude-mythos-5", "claude-mythos-preview", "claude-opus-5", "claude-sonnet-5", "claude-haiku-5",
            "claude-opus-4-8", "claude-opus-4-7", "claude-opus-4-6", "claude-sonnet-4-6", "claude-opus-4-5", "claude-sonnet-4-5", "claude-haiku-4-5",
        )    }
}

/** Set on a tool call's arguments when the model's streamed input was not valid JSON. */
const val INVALID_INPUT_KEY = "__locus_invalid_json"

internal fun parseObjectOrEmpty(json: String): JsonObject =
    runCatching { LlmJson.parseToJsonElement(json) as JsonObject }.getOrDefault(JsonObject(emptyMap()))

/** Anthropic usage counts as a [dev.locus.core.model.TokenUsage]. */
private fun usageOf(u: JsonObject): dev.locus.core.model.TokenUsage {
    val fresh = u.int("input_tokens") ?: 0
    val read = u.int("cache_read_input_tokens") ?: 0
    val write = u.int("cache_creation_input_tokens") ?: 0
    // The 1-hour part of the writes (`cache_creation` splits the total by lifetime), billed at 2x input.
    val write1h = (u["cache_creation"] as? JsonObject)?.int("ephemeral_1h_input_tokens") ?: 0
    val output = u.int("output_tokens") ?: 0
    // "Always ≤ `output_tokens`", which "remains the inclusive, authoritative total used for billing"
    // (platform.claude.com/docs/en/api/messages/create, Usage, read 2026-12-25): a part of the output, never added to it.
    val thinking = (u["output_tokens_details"] as? JsonObject)?.int("thinking_tokens") ?: 0
    return dev.locus.core.model.TokenUsage(
        fresh + read + write, output, read, write,
        reasoning = thinking.coerceIn(0, output.coerceAtLeast(0)), cacheWrite1h = write1h.coerceIn(0, write),
    )
}

/**
 * What a reply's usage says it ran on, as its price is listed: `fast` for fast mode, whose `usage.speed` "shows whether the
 * request ran at `"fast"` or `"standard"` speed" (platform.claude.com/docs/en/build-with-claude/fast-mode), else its
 * `service_tier`. Anthropic's Priority Tier is capacity bought ahead (platform.claude.com/docs/en/api/service-tiers), not
 * a dearer price per token as elsewhere, so it has a name of its own here. Both pages read 2027-01-01.
 */
private fun servedTier(u: JsonObject): String? =
    if (u.string("speed") == "fast") "fast" else u.string("service_tier")?.let { if (it == "priority") "commitment" else it }

/**
 * Refusal categories billed even when the model declined before any output (as of 2026-09; see
 * platform.claude.com/docs/en/build-with-claude/refusals-and-fallback, "How refusals are billed").
 */
private val BILLED_REFUSAL_CATEGORIES = setOf("bio", "frontier_llm", "reasoning_extraction")
