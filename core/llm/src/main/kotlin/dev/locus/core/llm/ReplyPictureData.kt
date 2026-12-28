package dev.locus.core.llm

import dev.locus.core.model.ReplyPictures
import io.ktor.client.statement.HttpResponse
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Where each format's documentation puts a picture in a reply (docs/design/reply-pictures.md), and the reply without
 * it: a turn kept for replay holds [ReplyPictures.NOTE] where the picture was, so its data is neither stored with the
 * message nor paid for again on every later request. All documentation read 2026-12-28.
 */
internal object ReplyPictureData {
    /**
     * A Gemini part that is a picture, `inlineData` with an image `mimeType`
     * (https://aistudio.google.com/docs/image-generation.md?generate-content=true). The type only tells a picture from
     * a sound here; what is shown goes by the bytes.
     */
    fun gemini(part: JsonObject): Boolean = (part["inlineData"] as? JsonObject)?.string("mimeType")?.startsWith("image/", ignoreCase = true) == true

    /** "Thinking" pictures are drafts, the last one the same as the reply's own (image generation guide), so none is shown. */
    fun thought(part: JsonObject): Boolean = (part["thought"] as? JsonPrimitive)?.booleanOrNull == true

    /**
     * [parts] of a stored Gemini turn without their pictures. The picture's signature goes with it: "The API does not
     * strictly enforce validation" outside function calls (https://aistudio.google.com/docs/thought-signatures.md),
     * and a signature on other content than it was made for would be wrong.
     */
    fun withoutGemini(parts: List<JsonObject>): List<JsonObject> =
        if (parts.none(::gemini)) parts else parts.mapNotNull { p -> if (!gemini(p)) p else if (thought(p)) null else buildJsonObject { put("text", ReplyPictures.NOTE) } }

    /** The same for a turn as it was stored: one from before pictures were shown still holds theirs, to be sent and paid for every time. */
    fun withoutStoredGemini(parts: JsonArray): JsonArray = if (parts.none { it is JsonObject && gemini(it) }) parts
    else JsonArray(parts.flatMap { if (it is JsonObject) withoutGemini(listOf(it)) else listOf(it) })

    /**
     * The pictures of a Chat Completions delta: `images[].image_url.url`, as OpenRouter
     * (https://openrouter.ai/openapi.json, `ChatAssistantImages`) and Vercel's AI Gateway
     * (https://vercel.com/docs/ai-gateway/sdks-and-apis/openai-chat-completions/image-generation) document it. OpenAI's
     * own API has none. Only a `data:` URL holds a picture; any other address is never opened.
     */
    fun chat(delta: JsonObject): List<ChatEvent.Picture> = (delta["images"] as? JsonArray).orEmpty().mapNotNull { image ->
        ((image as? JsonObject)?.get("image_url") as? JsonObject)?.string("url")?.takeIf { it.isNotBlank() }?.let { ChatEvent.Picture(dataOf(it)) }
    }

    /** What follows the comma of a `data:` URL; null for any other address. */
    private fun dataOf(url: String): String? = url.takeIf { it.startsWith("data:", ignoreCase = true) }?.substringAfter(',', "")

    /**
     * A Responses `image_generation_call` item's finished picture, its `result`
     * (https://developers.openai.com/api/docs/guides/tools-image-generation); null for any other item, and for one
     * without a result. Partial previews (`response.image_generation_call.partial_image`) are never asked for or read.
     */
    fun responses(item: JsonObject): String? = item.takeIf { it.string("type") == "image_generation_call" }?.string("result")?.takeIf { it.isNotBlank() }

    /** [item] of a Responses output, or in a finished picture's place an assistant message with the note. */
    fun withoutResponses(item: JsonObject): JsonObject = if (responses(item) == null) item else buildJsonObject {
        put("type", "message")
        put("role", "assistant")
        // A plain string, as a reply from another provider is sent; it isn't the reply's own text (toTurn reads parts only).
        put("content", ReplyPictures.NOTE)
    }
}

/** One Responses reply's pictures: an item comes when it's done and again in the finished response, and counts once. */
internal class ResponsesPictures {
    private val seen = HashSet<String>()

    /** Output items started and not done yet. */
    private var open = 0

    val any: Boolean get() = seen.isNotEmpty()

    /** Stands in for a finished response over a stream limit: the items that came are the reply. Null when it wasn't. */
    var whole: JsonObject? = null
        private set

    fun started() {
        open++
    }

    /** Not every server says that an item started. */
    fun done() {
        if (open > 0) open--
    }

    /**
     * The stream went over a limit. True when the reply is there all the same: a picture came and every item that started
     * is done, so what is left is the finished response, which repeats all of it, the pictures' data included.
     */
    fun tooLarge(): Boolean = (any && open == 0).also { if (it) whole = buildJsonObject { put("status", "completed") } }

    /** The picture in [item] when it's new. */
    fun event(item: JsonObject): ChatEvent.Picture? = ReplyPictureData.responses(item)
        ?.takeIf { data -> seen.add(item.string("id")?.takeIf { it.isNotBlank() } ?: data) }
        ?.let { ChatEvent.Picture(it) }

    /** Those of a finished [response]'s `output` that didn't come before. */
    fun rest(response: JsonObject): List<ChatEvent.Picture> =
        (response["output"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::event) }
}

/** [forEachSseEvent] for a reply with [pictures]: ends at a stream limit when all of it came ([ResponsesPictures.tooLarge]). */
internal suspend fun HttpResponse.forEachSseEvent(pictures: ResponsesPictures, onEvent: suspend (SseEvent) -> Unit) {
    try {
        forEachSseEvent(onEvent = onEvent)
    } catch (e: LlmException) {
        if (e.cause !is StreamTooLargeException || !pictures.tooLarge()) throw e
    }
}
