package dev.locus.core.agent

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ToolSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * What Locus sent for one model request, scrubbed ([SecretScrubber]) and split into the sections the
 * viewer shows. Built from the request body the adapter produces, so it reads like the wire format
 * (Anthropic content blocks, Chat Completions messages, Responses input items, Gemini contents) rather than Locus's own
 * model. Credentials never appear: they travel in headers, which are not part of the body at all.
 */
data class SentView(
    val format: ApiFormat,
    val provider: String,
    val model: String,
    /** The endpoint's host, e.g. `api.anthropic.com`; null on device. */
    val host: String?,
    /** Top-level request settings other than the content: `max_tokens`, `reasoning`, `stream`, … */
    val params: List<Pair<String, String>>,
    val system: String,
    val tools: List<SentTool>,
    val messages: List<SentMessage>,
    /** Rough per-section counts (about four characters a token); the provider reports only the total. */
    val estimate: Estimate,
    /** Prompt tokens the provider reported for this request, when the reply carried usage. */
    val reportedInputTokens: Int?,
    /** The scrubbed body, pretty-printed and capped ([MAX_COPY_CHARS]); for on-device, the conversation text. */
    val json: String,
    /** What the provider reported for this request in full (cache reads and writes), when the reply carried usage. */
    val reportedUsage: dev.locus.core.model.TokenUsage? = null,
    /**
     * How long the request asked the provider to keep what it cached, from its `cache_control` markers in
     * order: "1h" when every breakpoint asks for an hour, "1h + 5m" when the conversation's keeps the
     * default, "5m" for the default alone. Null where the request doesn't choose (automatic caching).
     */
    val cacheLifetime: String? = null,
    /** Earlier tool results this request sent cleared past a cold-cache gap ([ColdClearing]); null when none were. */
    val cleared: ColdClearing.Cleared? = null,
    /** What this request cost at models.dev's prices, or why that isn't known; null when the reply carried no usage. */
    val cost: Cost? = null,
) {
    val onDevice: Boolean get() = format == ApiFormat.ON_DEVICE

    /**
     * Whether this request's cache writes are Locus's estimate from the prompt size rather than the provider's count:
     * a Gemini 4 model on the Gemini API, which doesn't report them ([dev.locus.core.llm.GeminiCacheWrites]).
     */
    val writesEstimated: Boolean get() = dev.locus.core.llm.GeminiCacheWrites.estimated(format, model, host?.let { "https://$it" })

    /** One line on the provider's prompt cache for this request ([cacheLine]), or null with no usage reported. */
    val cache: String? get() = reportedUsage?.let { cacheLine(it, cacheLifetime, writesEstimated) }

    data class Estimate(val system: Int, val tools: Int, val messages: Int)

    /** The request's estimated cost ([dev.locus.core.model.RequestCost]), as receipts and Insights price it. */
    sealed interface Cost {
        data class Known(val usd: Double, val rough: Boolean = false, val charged: Boolean = false, val atLeast: Boolean = false) : Cost

        /** Model details (models.dev), where the prices come from, are switched off. */
        data object PricesOff : Cost

        /** They're on, but haven't been fetched yet. */
        data object NotLoaded : Cost

        /** models.dev lists no price for [model], the one that answered. */
        data class NoPrice(val model: String) : Cost
    }

    companion object {
        /** Clipboard transfers go over binder (about 1 MB); keep the copy well under it. */
        const val MAX_COPY_CHARS = 400_000

        /** Longest text shown in one block; the rest is in the copied JSON. */
        const val MAX_BLOCK_CHARS = 20_000

        /** Long text (a system prompt) is shown as several lazy-list items of about this size. */
        const val CHUNK_CHARS = 4_000

        private val pretty = Json { prettyPrint = true }

        fun estimateTokens(chars: Int): Int = (chars + 3) / 4

        /**
         * The cache line, after Claude Code's "Prompt cache" row: how much of the prompt was read from the
         * cache, what this request wrote to it, and whether it found the cache warm (it read something) or
         * cold (it read nothing, so the whole prompt was billed at the write or input price), e.g.
         * "warm · 93% read · 2.1K written (1h + 5m)". Anthropic reports reads and writes; OpenAI reads, and
         * writes on GPT-5.6 and later; others may report neither, which reads "none reported". Gemini reports reads
         * only: with [estimatedWrites] the written count is Locus's estimate from the prompt size and says so
         * ("about 6K written, estimated"), never as a count the provider gave.
         */
        fun cacheLine(usage: dev.locus.core.model.TokenUsage, lifetime: String? = null, estimatedWrites: Boolean = false): String {
            val read = usage.cacheRead.coerceAtLeast(0)
            val written = usage.cacheWrite.coerceAtLeast(0)
            if (read == 0 && written == 0 && lifetime == null) return "none reported"
            val share = if (usage.input > 0) (read * 100L / usage.input).toInt() else 0
            return buildList {
                add(if (read > 0) "warm" else "cold")
                add("$share% read")
                add(if (estimatedWrites && written > 0) "about ${compact(written)} written, estimated" else "${compact(written)} written" + (lifetime?.let { " ($it)" } ?: ""))
                usage.serverCompaction?.let { add("summarised on the server (${compact(it.input + it.output)} tokens)") }
            }.joinToString(" · ")
        }

        private fun compact(n: Int): String = when {
            n >= 1_000_000 -> String.format(java.util.Locale.ROOT, "%.1fM", n / 1_000_000.0)
            n >= 1_000 -> String.format(java.util.Locale.ROOT, "%.1fK", n / 1_000.0)
            else -> n.toString()
        }.replace(".0K", "K").replace(".0M", "M")

        /** [text] cut to [max] characters with a note saying how much was left out. */
        fun capped(text: String, max: Int, note: String = "copy as JSON for the rest"): String =
            if (text.length <= max) text else text.take(max) + "\n…[${text.length - max} more characters; $note]"

        /** [text] in pieces of about [size] characters, split at line ends where possible. */
        fun chunks(text: String, size: Int = CHUNK_CHARS): List<String> {
            if (text.length <= size) return listOf(text)
            val out = mutableListOf<String>()
            var start = 0
            while (start < text.length) {
                var end = (start + size).coerceAtMost(text.length)
                if (end < text.length) {
                    val newline = text.lastIndexOf('\n', end - 1)
                    if (newline > start + size / 2) end = newline + 1
                }
                out += text.substring(start, end)
                start = end
            }
            return out
        }

        /** A view of an HTTP request [body] built by the adapter for [format]. */
        fun fromBody(
            format: ApiFormat,
            provider: String,
            model: String,
            baseUrl: String,
            body: JsonObject,
            scrubber: SecretScrubber,
            reportedInputTokens: Int? = null,
            reportedUsage: dev.locus.core.model.TokenUsage? = null,
        ): SentView {
            val clean = scrubber.scrub(body) as JsonObject
            val (system, messages, leadChars) = sections(format, clean)
            val tools = if (format == ApiFormat.GEMINI) GeminiSentView.tools(clean) else flattenTools(clean.array("tools"))
            val params = clean.filterKeys { it !in CONTENT_KEYS }.map { (k, v) -> k to (if (v is JsonPrimitive) v.content else v.toString()) }
            return SentView(
                format = format,
                provider = provider,
                model = model,
                host = runCatching { java.net.URI(baseUrl.trim()).host }.getOrNull(),
                params = params,
                system = system,
                tools = tools,
                messages = messages,
                estimate = Estimate(
                    system = estimateTokens(system.length),
                    tools = estimateTokens(upFront(clean["tools"])?.toString()?.length ?: 0),
                    messages = estimateTokens((((clean["messages"] ?: clean["input"] ?: clean["contents"])?.toString()?.length ?: 0) - leadChars).coerceAtLeast(0)),
                ),
                reportedInputTokens = reportedInputTokens ?: reportedUsage?.input,
                reportedUsage = reportedUsage,
                cacheLifetime = cacheLifetimes(clean),
                json = capped(pretty.encodeToString(JsonObject.serializer(), clean), MAX_COPY_CHARS, "cut for the clipboard"),
            )
        }

        /** The body's system prompt, its turns, and the length of an input item shown as the system prompt instead. */
        private fun sections(format: ApiFormat, clean: JsonObject): Triple<String, List<SentMessage>, Int> = when (format) {
            ApiFormat.ANTHROPIC_MESSAGES -> Triple(anthropicSystem(clean["system"]), clean.array("messages").map(::anthropicMessage), 0)
            ApiFormat.GEMINI -> Triple(GeminiSentView.system(clean), GeminiSentView.messages(clean), 0)
            ApiFormat.OPENAI_CHAT -> {
                val all = clean.array("messages")
                Triple(
                    all.filter { it.str("role") == "system" }.joinToString("\n\n") { contentText(it["content"]) },
                    all.filter { it.str("role") != "system" }.map(::chatMessage),
                    0,
                )
            }
            else -> {
                // On GPT-6.2 and later the system prompt is the first input item, a developer message, instead
                // of `instructions` (SystemPlacement in core/llm): shown as the system prompt all the same.
                val input = clean.array("input")
                val lead = input.firstOrNull()?.takeIf { clean["instructions"] == null && it.str("role") == "developer" }
                Triple(
                    clean.str("instructions") ?: lead?.let { contentText(it["content"]) }.orEmpty(),
                    responsesMessages(if (lead != null) input.drop(1) else input),
                    lead?.toString()?.length ?: 0,
                )
            }
        }

        /**
         * A view of an on-device turn: LiteRT-LM gets a system instruction, tool declarations and the
         * conversation as text, not an HTTP body.
         */
        fun fromOnDevice(
            provider: String,
            model: String,
            system: String,
            tools: List<ToolSpec>,
            turns: List<Pair<String, String>>,
            scrubber: SecretScrubber,
        ): SentView {
            val cleanSystem = scrubber.scrub(system)
            val cleanTurns = turns.map { (role, text) -> role to scrubber.scrub(text) }
            val sentTools = tools.map { SentTool(it.name, scrubber.scrub(it.description), pretty.encodeToString(JsonElement.serializer(), scrubber.scrub(it.inputSchema))) }
            val text = buildString {
                append("[system]\n").append(cleanSystem).append("\n\n")
                if (sentTools.isNotEmpty()) append("[tools] ").append(sentTools.joinToString(", ") { it.name }).append("\n\n")
                cleanTurns.forEach { (role, t) -> append('[').append(role).append("]\n").append(t).append("\n\n") }
            }.trimEnd()
            return SentView(
                format = ApiFormat.ON_DEVICE,
                provider = provider,
                model = model,
                host = null,
                params = emptyList(),
                system = cleanSystem,
                tools = sentTools,
                messages = cleanTurns.map { (role, t) -> SentMessage(role, listOf(SentBlock.Text(t))) },
                estimate = Estimate(
                    system = estimateTokens(cleanSystem.length),
                    tools = estimateTokens(sentTools.sumOf { it.name.length + it.description.length + it.schema.length }),
                    messages = estimateTokens(cleanTurns.sumOf { it.second.length }),
                ),
                reportedInputTokens = null,
                json = capped(text, MAX_COPY_CHARS, "cut for the clipboard"),
            )
        }

        private val CONTENT_KEYS = setOf("system", "messages", "input", "instructions", "tools", "systemInstruction", "contents")

        /** The lifetimes of [body]'s `cache_control` markers, in request order and without repeats; null when it has none. */
        internal fun cacheLifetimes(body: JsonElement): String? {
            val found = mutableListOf<String>()
            fun walk(e: JsonElement) {
                when (e) {
                    is JsonObject -> e.forEach { (k, v) ->
                        if (k == "cache_control" && v is JsonObject) found += ((v["ttl"] as? JsonPrimitive)?.contentOrNull ?: "5m") else walk(v)
                    }
                    is JsonArray -> e.forEach(::walk)
                    else -> Unit
                }
            }
            // The API reads tools, then system, then messages: walk them in that order.
            (body as? JsonObject)?.let { o -> listOf("tools", "system", "messages").forEach { k -> o[k]?.let(::walk) } }
            return found.distinct().takeIf { it.isNotEmpty() }?.joinToString(" + ")
        }

        private fun anthropicSystem(e: JsonElement?): String = when (e) {
            is JsonPrimitive -> e.contentOrNull.orEmpty()
            is JsonArray -> e.mapNotNull { (it as? JsonObject)?.str("text") }.joinToString("\n\n")
            else -> ""
        }

        private fun anthropicMessage(m: JsonObject): SentMessage {
            val content = m["content"]
            val blocks = if (content is JsonArray) content.mapNotNull { it as? JsonObject }.map(::anthropicBlock) else listOf(SentBlock.Text(contentText(content)))
            return SentMessage(m.str("role").orEmpty(), blocks)
        }

        private fun anthropicBlock(b: JsonObject): SentBlock = when (b.str("type")) {
            "text" -> SentBlock.Text(b.str("text").orEmpty())
            "tool_use" -> SentBlock.ToolCall(b.str("name").orEmpty(), b.str("id").orEmpty(), prettyOf(b["input"]))
            "tool_result" -> SentBlock.ToolResult(b.str("tool_use_id").orEmpty(), contentText(b["content"]), (b["is_error"] as? JsonPrimitive)?.contentOrNull == "true")
            "image", "document" -> SentBlock.Attachment((b["source"] as? JsonObject)?.str("data") ?: b.str("type").orEmpty())
            else -> SentBlock.Other(b.str("type") ?: "block", prettyOf(b))
        }

        private fun chatMessage(m: JsonObject): SentMessage {
            val role = m.str("role").orEmpty()
            val blocks = mutableListOf<SentBlock>()
            when (val content = m["content"]) {
                is JsonArray -> content.mapNotNull { it as? JsonObject }.forEach { part ->
                    blocks += when (part.str("type")) {
                        "text" -> SentBlock.Text(part.str("text").orEmpty())
                        "image_url" -> SentBlock.Attachment((part["image_url"] as? JsonObject)?.str("url").orEmpty())
                        "input_audio" -> SentBlock.Attachment((part["input_audio"] as? JsonObject)?.str("data").orEmpty())
                        else -> SentBlock.Other(part.str("type") ?: "part", prettyOf(part))
                    }
                }
                else -> contentText(content).takeIf { it.isNotEmpty() }?.let {
                    blocks += if (role == "tool") SentBlock.ToolResult(m.str("tool_call_id").orEmpty(), it, it.startsWith("ERROR: ")) else SentBlock.Text(it)
                }
            }
            m.array("tool_calls").forEach { call ->
                val fn = call["function"] as? JsonObject
                blocks += SentBlock.ToolCall(fn?.str("name").orEmpty(), call.str("id").orEmpty(), prettyText(fn?.str("arguments").orEmpty()))
            }
            return SentMessage(role, blocks)
        }

        /** Responses input items, grouped into messages: consecutive items of the same role share one. */
        private fun responsesMessages(items: List<JsonObject>): List<SentMessage> {
            val out = mutableListOf<SentMessage>()
            fun add(role: String, block: SentBlock) {
                val last = out.lastOrNull()
                if (last != null && last.role == role) out[out.lastIndex] = last.copy(blocks = last.blocks + block) else out += SentMessage(role, listOf(block))
            }
            for (item in items) {
                when (item.str("type")) {
                    "message", null -> {
                        val role = item.str("role").orEmpty()
                        when (val content = item["content"]) {
                            is JsonArray -> content.mapNotNull { it as? JsonObject }.forEach { part ->
                                add(role, when (part.str("type")) {
                                    "input_text", "output_text" -> SentBlock.Text(part.str("text").orEmpty())
                                    "input_image" -> SentBlock.Attachment(part.str("image_url").orEmpty())
                                    "input_audio" -> SentBlock.Attachment(part.str("audio_url").orEmpty())
                                    else -> SentBlock.Other(part.str("type") ?: "part", prettyOf(part))
                                })
                            }
                            else -> add(role, SentBlock.Text(contentText(content)))
                        }
                    }
                    "function_call" -> add("assistant", SentBlock.ToolCall(item.str("name").orEmpty(), item.str("call_id").orEmpty(), prettyText(item.str("arguments").orEmpty())))
                    "function_call_output" -> {
                        val output = contentText(item["output"])
                        add("tool", SentBlock.ToolResult(item.str("call_id").orEmpty(), output, output.startsWith("ERROR: ")))
                    }
                    else -> add("assistant", SentBlock.Other(item.str("type").orEmpty(), prettyOf(item)))
                }
            }
            return out
        }

        /**
         * The tools that enter the model's context up front: deferred ones (`defer_loading`, provider-native
         * tool search) are sent but kept out of it until a search loads them, so they aren't counted; a
         * namespace whose tools are all deferred counts as its name and description.
         */
        internal fun upFront(tools: JsonElement?): JsonElement? {
            val list = tools as? JsonArray ?: return tools
            fun deferred(t: JsonObject) = (t["defer_loading"] as? JsonPrimitive)?.contentOrNull == "true"
            return JsonArray(
                list.mapNotNull { e ->
                    val t = e as? JsonObject ?: return@mapNotNull e
                    when {
                        deferred(t) -> null
                        t.str("type") == "namespace" -> JsonObject(t + ("tools" to JsonArray((t["tools"] as? JsonArray).orEmpty().filter { (it as? JsonObject)?.let(::deferred) != true })))
                        else -> t
                    }
                },
            )
        }

        /** Tools as sent, with a namespace's tools (ChatGPT plan route) listed individually. */
        private fun flattenTools(tools: List<JsonObject>): List<SentTool> = tools.flatMap { t ->
            if (t.str("type") == "namespace") flattenTools((t["tools"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map { inner -> JsonObject(inner + ("name" to JsonPrimitive("${t.str("name")}.${inner.str("name")}"))) })
            else {
                val fn = t["function"] as? JsonObject ?: t
                listOf(SentTool(fn.str("name").orEmpty(), fn.str("description").orEmpty(), prettyOf(fn["input_schema"] ?: fn["parameters"])))
            }
        }

        private fun contentText(e: JsonElement?): String = when (e) {
            is JsonPrimitive -> e.contentOrNull.orEmpty()
            is JsonArray -> e.mapNotNull { (it as? JsonObject)?.let(::partText) ?: (it as? JsonPrimitive)?.contentOrNull }.joinToString("\n")
            null -> ""
            else -> e.toString()
        }

        /**
         * One part of an array content as text. An image inside a tool result (view_image) shows as the label
         * the scrubber already put in place of its bytes (`[image, 312.4 KB]`), never the base64.
         */
        private fun partText(o: JsonObject): String? = when (o.str("type")) {
            "image" -> (o["source"] as? JsonObject)?.str("data") ?: "[image]"
            "input_image" -> o.str("image_url") ?: "[image]"
            "image_url" -> (o["image_url"] as? JsonObject)?.str("url") ?: "[image]"
            else -> o.str("text") ?: o.str("data")
        }

        private fun prettyOf(e: JsonElement?): String = e?.let { pretty.encodeToString(JsonElement.serializer(), it) }.orEmpty()

        private fun prettyText(json: String): String = runCatching { prettyOf(Json.parseToJsonElement(json)) }.getOrDefault(json)

        private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        private fun JsonObject.array(key: String): List<JsonObject> = (this[key] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

        private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
    }
}

data class SentTool(val name: String, val description: String, val schema: String)

data class SentMessage(val role: String, val blocks: List<SentBlock>)

sealed interface SentBlock {
    data class Text(val text: String) : SentBlock

    data class ToolCall(val name: String, val id: String, val arguments: String) : SentBlock

    data class ToolResult(val callId: String, val content: String, val isError: Boolean) : SentBlock

    /** An attachment, already replaced by its label (`[image, 1.2 MB]`) or a note. */
    data class Attachment(val label: String) : SentBlock

    /** Anything else the provider gets back verbatim: thinking, reasoning items, compaction. */
    data class Other(val type: String, val json: String) : SentBlock
}
