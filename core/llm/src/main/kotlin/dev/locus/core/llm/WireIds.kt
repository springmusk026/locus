package dev.locus.core.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.security.MessageDigest

/**
 * Tool-call ids in the form the provider a request goes to accepts (#526, #587). A chat keeps the ids its calls were
 * made with ([CallIds]); a backup model, a mid-chat switch or an on-device template can need another form. Each rule
 * keeps an id that already fits as it is, so a chat that never left its provider sends the bytes it always did
 * (and its prompt cache holds), and maps one that doesn't to a fixed stand-in: the same id always maps to the same
 * stand-in, so a call and the result that answers it still match, request after request. Ids are only changed on the
 * wire; the chat keeps its own.
 *
 * - [anthropic]: `^[a-zA-Z0-9_-]+$`, the pattern the Messages API checks `tool_use.id` and `tool_result.tool_use_id`
 *   against ("String should match pattern"). Kimi/Moonshot ids such as `functions.read_file:0` don't fit.
 * - [openAi]: at most 40 characters on OpenAI's own API (`string_above_max_length` on `messages[].tool_calls[].id`).
 * - [mistral]: exactly nine letters or digits, which Mistral's API, vLLM's Mistral tokenizer (mistral_common: "Tool
 *   call id was … but must be a-z, A-Z, 0-9, with a length of 9") and Mistral Nemo's chat template (it raises "Tool
 *   call IDs should be alphanumeric strings with length 9!") require. Nine letters or digits fit every other rule too.
 */
object WireIds {
    /** How a provider wants its ids. */
    enum class Rule { AS_IS, ANTHROPIC, OPENAI, MISTRAL }

    /** [id] as [rule] accepts it. */
    fun fit(id: String, rule: Rule): String = when (rule) {
        Rule.AS_IS -> id
        Rule.ANTHROPIC -> anthropic(id)
        Rule.OPENAI -> openAi(id)
        Rule.MISTRAL -> mistral(id)
    }

    fun anthropic(id: String): String = if (ANTHROPIC_ID.matches(id) && id.length <= ANTHROPIC_MAX) id else "toolu_" + digest(id, STAND_IN_CHARS)

    /**
     * A replayed Messages turn ([dev.locus.core.model.Message.rawPayload]) with each `tool_use` id that [anthropic]
     * would change changed the same way, so it still matches its result. Anthropic's own ids fit and stay; an
     * Anthropic-compatible server's (Kimi's `functions.name:0`) don't, and would be refused after a switch.
     */
    fun anthropicBlocks(blocks: JsonArray): JsonArray {
        if (blocks.none { (it as? JsonObject)?.toolUseId()?.let { id -> anthropic(id) != id } == true }) return blocks
        return JsonArray(
            blocks.map { b ->
                val o = b as? JsonObject ?: return@map b
                val id = o.toolUseId() ?: return@map b
                JsonObject(o + ("id" to JsonPrimitive(anthropic(id))))
            },
        )
    }

    private fun JsonObject.toolUseId(): String? =
        if ((this["type"] as? JsonPrimitive)?.contentOrNull == "tool_use") (this["id"] as? JsonPrimitive)?.contentOrNull else null

    fun openAi(id: String): String = if (id.isNotEmpty() && id.length <= OPENAI_MAX) id else "call_" + digest(id, STAND_IN_CHARS)

    fun mistral(id: String): String = if (MISTRAL_ID.matches(id)) id else digest(id, MISTRAL_LENGTH)

    /**
     * The rule for a Chat Completions request to [baseUrl] for [model]: Mistral's API, and Mistral's models on any
     * host (their tokenizer checks the id wherever they run); OpenAI's own API; otherwise ids go as they are.
     */
    fun chatRule(baseUrl: String, model: String): Rule {
        val host = runCatching { java.net.URI(baseUrl.trim()).host?.lowercase() }.getOrNull().orEmpty()
        val name = model.trim().lowercase().substringAfterLast('/')
        return when {
            host == "api.mistral.ai" || MISTRAL_FAMILY.any { name.startsWith(it) } -> Rule.MISTRAL
            host == "api.openai.com" -> Rule.OPENAI
            else -> Rule.AS_IS
        }
    }

    /** [length] letters and digits from SHA-256 of [id]: fixed for a given id, so a call and its result agree. */
    private fun digest(id: String, length: Int): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
        val out = StringBuilder(length)
        var i = 0
        while (out.length < length) {
            out.append(ALPHABET[(bytes[i % bytes.size].toInt() and BYTE_MASK) % ALPHABET.length])
            i++
        }
        return out.toString()
    }

    private val ANTHROPIC_ID = Regex("^[a-zA-Z0-9_-]+$")
    private val MISTRAL_ID = Regex("^[a-zA-Z0-9]{9}$")
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    private const val BYTE_MASK = 0xff
    private const val MISTRAL_LENGTH = 9
    private const val OPENAI_MAX = 40
    private const val ANTHROPIC_MAX = 64
    private const val STAND_IN_CHARS = 24

    /** Model-name starts of Mistral's own models, as their hosts list them (`mistral-large-…`, `devstral-…`). */
    private val MISTRAL_FAMILY = listOf("mistral", "mixtral", "magistral", "devstral", "codestral", "ministral", "pixtral", "voxtral", "open-mistral", "open-mixtral")
}
