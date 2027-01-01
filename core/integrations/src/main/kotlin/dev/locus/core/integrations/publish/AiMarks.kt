package dev.locus.core.integrations.publish

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * The marks that say, for machines, which parts of a published page an AI wrote (docs/design/ai-marks.md): attributes on
 * each part and one JSON-LD block that lists them. What the user wrote gets neither.
 */
object AiMarks {
    /** The page's generator meta tag: the program that made the markup. */
    const val GENERATOR_META = "<meta name=\"generator\" content=\"Locus\">"

    /** IPTC's term for media made by a generative model; its identifier is an `http` URI, and nothing fetches it. */
    const val IPTC_AI = "http://cv.iptc.org/newscodes/digitalsourcetype/trainedAlgorithmicMedia"

    /** schema.org's member of the same meaning, for `digitalSourceType`. */
    const val SCHEMA_AI = "https://schema.org/TrainedAlgorithmicMediaDigitalSource"

    /**
     * [id] when it can be public: a plain model id such as `gpt-5.2` or `google/gemma-3`. Null for one that may hold
     * something of the user's: a path, an address, an account, project or deployment, a fine-tune (its name holds the
     * organisation's), or anything of another shape. The provider's name and address are never asked for.
     */
    fun publicModel(id: String?): String? {
        val model = id?.trim().orEmpty()
        val parts = model.split('/')
        val private = !MODEL.matches(model) || model.startsWith("ft:") || model.startsWith("arn:") ||
            // A folder or a host in front of the name; only the last part may hold a dot or a colon.
            parts.dropLast(1).any { it in PRIVATE_PARTS || it.isEmpty() || '.' in it || ':' in it } || parts.last().isEmpty()
        return model.takeUnless { private }
    }

    /** One part an AI wrote: [id] is its element's id on the page (null for the page itself), [model] already public. */
    data class AiPart(val id: String?, val model: String?)

    /** The attributes of [part]'s element. */
    fun attributes(part: AiPart): String = buildString {
        part.id?.let { append(" id=\"").append(PublishPage.escape(it)).append('"') }
        append(" data-ai-generated=\"true\"")
        part.model?.let { append(" data-ai-model=\"").append(PublishPage.escape(it)).append('"') }
        append(" data-digital-source-type=\"").append(IPTC_AI).append('"')
    }

    /** The JSON-LD of a chat page: a conversation whose AI parts carry the source type, the conversation itself none. */
    fun conversation(parts: List<AiPart>): String = script(
        buildJsonObject {
            put("@context", "https://schema.org")
            put("@type", "Conversation")
            putJsonArray("hasPart") { parts.forEach { add(work(it)) } }
        },
    )

    /** The JSON-LD of a page an AI wrote whole (an artifact from a reply). */
    fun page(model: String?): String = script(JsonObject(buildJsonObject { put("@context", "https://schema.org") } + work(AiPart(null, model))))

    private fun work(part: AiPart): JsonObject = buildJsonObject {
        put("@type", "CreativeWork")
        part.id?.let { put("@id", "#$it") }
        put("digitalSourceType", SCHEMA_AI)
        put("creditText", part.model?.let { "Locus ($it)" } ?: "Locus")
    }

    /**
     * [json] as a data block. `<`, `>` and `&` are written as JSON escapes, so no value can close the element or open a
     * comment. A block of this type is never run, so the page's CSP stays without scripts.
     */
    internal fun script(json: JsonObject): String {
        val safe = json.toString().replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026")
        return "<script type=\"application/ld+json\">$safe</script>"
    }

    private val MODEL = Regex("[A-Za-z0-9][A-Za-z0-9._:/+-]{0,99}(?:@[a-z0-9]{1,20})?")
    private val PRIVATE_PARTS = setOf("projects", "accounts", "deployments", "endpoints", "locations", "tunedModels", "home", "Users")
}
