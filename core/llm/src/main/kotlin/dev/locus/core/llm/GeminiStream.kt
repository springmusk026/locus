package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * One `streamGenerateContent?alt=sse` reply, read event by event. Each event is a whole `GenerateContentResponse`
 * (https://aistudio.google.com/api-reference/generate-content/stream-generate-content) carrying the next parts of
 * `candidates[0].content`, and the last ones a `finishReason` and the final `usageMetadata`.
 *
 * The parts are kept as the API sent them, for replay ([GeminiWire.RAW_PARTS]): thought signatures are opaque and
 * must go back "exactly as received", and "Don't concatenate parts with signatures together. Don't merge one part
 * with a signature with another part without a signature" (thought signatures guide,
 * https://aistudio.google.com/docs/thought-signatures.md?generate-content=true). So streamed text pieces are joined
 * only while neither carries a signature, and a part with a signature is kept even when its text is empty (the guide:
 * "the model may return the thought signature in a part with an empty text content part").
 *
 * A picture is reported as it comes ([ChatEvent.Picture]) and not kept: a note stands in its place
 * ([ReplyPictureData]). Any other part that isn't text or a call (a sound, say) is kept for replay only, as before.
 */
internal class GeminiStream(
    private val provider: String,
    /** The ids the chat's calls already have; a call with none, or with one of these, gets a fresh id ([CallIds]). */
    usedIds: Set<String>,
    /** The request's usage with its estimated cache writes ([GeminiCacheWrites]), for the first report and the turn alike. */
    private val withWrites: (dev.locus.core.model.TokenUsage) -> dev.locus.core.model.TokenUsage = { it },
    /** Which model answered, by `modelVersion`, and on which tier. What Google names there after routing a request to another model is undocumented. */
    private val billing: ReplyBilling,
) {
    private val parts = mutableListOf<Built>()
    private val calls = mutableListOf<Part.ToolCall>()
    private val seen = HashSet(usedIds)
    private val idPrefix = CallIds.replyPrefix()

    /** The reply's text so far, thoughts and pictures left out. */
    private val answer = StringBuilder()

    /** A picture came after some text, and no text since. */
    private var afterPicture = false
    private var finishReason: String? = null
    private var finishMessage: String? = null
    private var blockReason: String? = null
    private var usage: JsonObject? = null

    /** Whether the reply ended: a candidate's `finishReason`, or the prompt was blocked (no candidates come then). */
    val finished: Boolean get() = finishReason != null || blockReason != null

    /** A streamed part: [base] as received, with the text of the plain text parts joined to it in [text]. */
    private class Built(val base: JsonObject, val text: StringBuilder?) {
        val joinable: Boolean get() = text != null && base.keys.all { it in PLAIN_KEYS }
        val thought: Boolean get() = (base["thought"] as? JsonPrimitive)?.booleanOrNull == true
        fun build(): JsonObject = if (text == null) base else JsonObject(base + ("text" to JsonPrimitive(text.toString())))
    }

    fun handle(chunk: JsonObject): List<ChatEvent> {
        (chunk["error"] as? JsonObject)?.let { throw GeminiErrors.stream(provider, it) }
        val events = mutableListOf<ChatEvent>()
        billing.seen(chunk.string("modelVersion"), (chunk["usageMetadata"] as? JsonObject)?.string("serviceTier"))
        (chunk["usageMetadata"] as? JsonObject)?.let { u ->
            // The prompt is billed from the first count on, even if the stream breaks later (#529). Reported once per
            // request: core/agent AttemptSpend takes each report as a request of its own. A failure later reports the
            // last count as a final bill ([bill]), which replaces this one.
            if (usage == null) events += ChatEvent.UsageSoFar(usageOf(u))
            usage = u
        }
        ((chunk["promptFeedback"] as? JsonObject)?.string("blockReason"))?.takeIf { it.isNotBlank() }?.let { blockReason = it }
        val candidate = (chunk["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return events
        candidate.string("finishReason")?.takeIf { it.isNotBlank() }?.let { finishReason = it }
        candidate.string("finishMessage")?.let { finishMessage = it }
        val content = candidate["content"] as? JsonObject
        (content?.get("parts") as? JsonArray).orEmpty().forEach { (it as? JsonObject)?.let { p -> add(p, events) } }
        return events
    }

    private fun add(part: JsonObject, events: MutableList<ChatEvent>) {
        val call = part["functionCall"] as? JsonObject
        val text = (part["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        when {
            call != null -> {
                parts += Built(part, null)
                events += ChatEvent.ToolCallStarted(callFrom(call).id, call.string("name").orEmpty())
            }
            text != null -> addText(part, text, events)
            ReplyPictureData.gemini(part) -> {
                ReplyPictureData.withoutGemini(listOf(part)).forEach { parts += Built(it, null) }
                if (ReplyPictureData.thought(part)) return
                afterPicture = answer.isNotBlank()
                billing.picture()
                events += ChatEvent.Picture((part["inlineData"] as? JsonObject)?.string("data").orEmpty())
            }
            else -> parts += Built(part, null)
        }
    }

    private fun addText(part: JsonObject, text: String, events: MutableList<ChatEvent>) {
        val incoming = Built(part, StringBuilder())
        val last = parts.lastOrNull()
        when {
            incoming.joinable && last != null && last.joinable && last.thought == incoming.thought -> last.text!!.appendCapped(text, StreamLimits.Default.textChars, "a reply's text")
            // Nothing to keep: no text, no signature, nothing else.
            text.isEmpty() && incoming.joinable -> return
            else -> parts += incoming.also { it.text!!.appendCapped(text, StreamLimits.Default.textChars, "a reply's text") }
        }
        if (text.isNotEmpty()) events += if (incoming.thought) ChatEvent.ReasoningDelta(text) else ChatEvent.TextDelta(answered(text))
    }

    /** [text] as the reply's next words: a new paragraph after a picture, since the pictures are shown under the text. */
    private fun answered(text: String): String {
        val next = if (afterPicture && !text.startsWith("\n")) "\n\n$text" else text
        afterPicture = false
        answer.append(next)
        return next
    }

    /** The call [call] is, with the API's id when it gave one the chat hasn't used, else a fresh one. */
    private fun callFrom(call: JsonObject): Part.ToolCall {
        val apiId = call.string("id")?.takeIf { it.isNotBlank() }
        val id = if (apiId != null && seen.add(apiId)) apiId else "$idPrefix${calls.size}".also { seen += it }
        val args = call["args"] as? JsonObject ?: JsonObject(emptyMap())
        return Part.ToolCall(id, call.string("name").orEmpty(), args.toString()).also { calls += it }
    }

    /** What ending this way means when it isn't a reply ([GeminiErrors.finishFailure]); null for a reply. */
    fun failure(): LlmException? = GeminiErrors.finishFailure(provider, finishReason, finishMessage)

    /**
     * The request's whole bill when it fails ([reportingBill], #858): the last `usageMetadata`, thinking included, with
     * the estimated writes. "The last chunk carries the totals" (API reference); whether earlier counts are cumulative
     * the page doesn't say, so the last one is taken. Before the reply ended that count may be short (the first one often
     * has only the prompt), so it's reported as partial. Null before any count.
     */
    fun bill(): ChatEvent.UsageSoFar? = usage?.let { ChatEvent.UsageSoFar(usageOf(it), final = true, servedModel = billing.servedModel, partial = !finished) }

    private fun usageOf(u: JsonObject) = billing.mark(withWrites(GeminiErrors.usage(u)), u)

    fun finish(): AssistantTurn {
        val built = parts.map { it.build() }
        val refused = blockReason ?: finishReason?.takeIf(GeminiErrors::blocked)
        return AssistantTurn(
            text = answer.toString(),
            toolCalls = calls.toList(),
            stopReason = if (blockReason != null) StopReason.REFUSAL else GeminiErrors.stopReason(finishReason, calls.isNotEmpty()),
            format = ApiFormat.GEMINI,
            rawPayload = if (built.isEmpty()) null else GeminiWire.rawPayload(built, calls.map { it.id }),
            refusalDetail = refused?.let { reason ->
                if (blockReason != null) "The prompt was blocked ($reason)." else listOfNotNull(reason, finishMessage?.takeIf { it.isNotBlank() }).joinToString(": ")
            },
            usage = usage?.let(::usageOf),
            servedModel = billing.servedModel,
        )
    }

    private companion object {
        /** A part with only these keys is plain text, which later plain text of the same kind may join. */
        val PLAIN_KEYS = setOf("text", "thought")
    }
}

/** What a Gemini assistant turn keeps in [dev.locus.core.model.Message.rawPayload]. */
internal object GeminiWire {
    /** The turn's parts exactly as received, sent back unchanged on later requests. */
    const val RAW_PARTS = "parts"

    /** Locus's id for each `functionCall` part, in order: which call a tool result answers. */
    const val CALL_IDS = "callIds"

    /**
     * Gemini's signature for each of a stored Gemini reply's calls, by Locus's call id, the first call's
     * [GeminiContents.SKIP_SIGNATURE] when it has none: for the same reply sent to Gemini's OpenAI-compatible endpoint.
     */
    fun signatures(message: Message): Map<String, String> {
        val raw = message.rawPayload?.takeIf { message.format == ApiFormat.GEMINI }?.let { runCatching { LlmJson.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        val ids = (raw?.get(CALL_IDS) as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
        val calls = (raw?.get(RAW_PARTS) as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.filter { it["functionCall"] != null }
        val signed = ids.zip(calls).mapNotNull { (id, part) -> (part["thoughtSignature"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }?.let { id to it } }.toMap()
        val first = message.toolCalls.firstOrNull()?.id ?: return signed
        return if (first in signed) signed else signed + (first to GeminiContents.SKIP_SIGNATURE)
    }

    fun rawPayload(parts: List<JsonObject>, callIds: List<String>): String = buildJsonObject {
        put(RAW_PARTS, JsonArray(parts))
        put(CALL_IDS, JsonArray(callIds.map(::JsonPrimitive)))
    }.toString()
}
