package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.RequestFieldRules
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.serialization.json.JsonObject

/** No fields added to a provider's requests. */
internal val NO_FIELDS = JsonObject(emptyMap())

/**
 * [inner], a model whose requests carry [fields] the user added to the provider (#898): a 400 or 422 that names one of
 * them says so and points to the setting ([LlmErrorText.Kind.FIELD_REFUSED]), in place of the provider's words alone.
 * It reads the failure the adapter ends with, so the adapters' own retries (a refused cache hint, say) come first.
 */
internal class AddedFieldsChatModel(override val inner: ChatModel, private val provider: String, val fields: JsonObject) : WrappingChatModel {
    override val format: ApiFormat get() = inner.format

    override fun stream(request: ChatRequest): Flow<ChatEvent> = inner.stream(request).catch { e -> throw reworded(e) ?: e }

    private fun reworded(e: Throwable): LlmException? {
        val failure = (e as? LlmException)?.takeIf { it.httpStatus == HTTP_BAD_REQUEST || it.httpStatus == HTTP_UNPROCESSABLE }
        val field = failure?.rawBody?.let { AddedFieldRefusal.named(it, fields, format) } ?: return null
        val words = failure.text?.takeIf { it.kind == LlmErrorText.Kind.PROVIDER_WORDS }?.values?.last() ?: failure.message.orEmpty()
        val text = LlmErrorText(LlmErrorText.Kind.FIELD_REFUSED, listOf(provider, field, words))
        return LlmException(
            text.english, failure.httpStatus, retryable = false, cause = failure, kind = failure.kind, retryAfterMs = failure.retryAfterMs,
            rawBody = failure.rawBody, errorCode = failure.errorCode, requestId = failure.requestId, responseId = failure.responseId, text = text,
        )
    }

    private companion object {
        const val HTTP_BAD_REQUEST = 400
        const val HTTP_UNPROCESSABLE = 422
    }
}

/**
 * Which added field a provider's error is about. Many names are ordinary words (`user`, `provider`, `stop`), so a mention
 * isn't enough: the error has to point at the field, as its `param` or path, or in quotes or after a word such as
 * "parameter" in a sentence that says something is wrong. An error about the conversation or a tool's schema, which may
 * hold the same name, doesn't count.
 */
internal object AddedFieldRefusal {
    /** The path of the one of [fields] that [body] blames (`metadata`, `output_config.format`), or null. */
    fun named(body: String, fields: JsonObject, format: ApiFormat): String? {
        val sentences = FieldRefusal.sentences(body).filterNot { CONTENT.containsMatchIn(it) }
        return paths(fields, format).firstOrNull { path -> sentences.any { blames(it, path) } }
    }

    /** Each added field, and inside an object Locus also writes, each added key. */
    private fun paths(fields: JsonObject, format: ApiFormat): List<String> = fields.flatMap { (name, value) ->
        if (value is JsonObject && RequestFieldRules.shared(format, name)) value.keys.map { "$name.$it" } else listOf(name)
    }

    private fun blames(sentence: String, path: String): Boolean {
        val name = spellings(path.substringAfterLast('.'))
        val parent = if ('.' in path) "(?:${spellings(path.substringBefore('.'))}\\.)?" else ""
        val full = "$parent$name(?:[.\\[][\\w.\\[\\]]*)?"
        fun has(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(sentence)
        val pointed = has("""["'`“‘]$full["'`”’]""") || has("""\b$FIELD_WORD\b\W{1,4}$full(?!\w)""") || (COMPOUND.containsMatchIn(path) && has("""(?<!\w)$full(?!\w)"""))
        return Regex("""^\W*(?:body\.)?$full\s*:""").containsMatchIn(sentence) || (pointed && WRONG.containsMatchIn(sentence))
    }

    /** [name] as written, and as Google's errors spell it (`response_schema` for `responseSchema`). */
    private fun spellings(name: String): String {
        val snake = name.replace(Regex("(?<=[a-z0-9])([A-Z])")) { "_" + it.value.lowercase() }
        return "(?:${Regex.escape(name)}|${Regex.escape(snake)})"
    }

    private const val FIELD_WORD = "(?:parameters?|arguments?|fields?|names?|property|properties|keys?|inputs?|supplied|permitted)"

    /** A name no sentence has by chance: with an underscore or a capital inside. */
    private val COMPOUND = Regex("[a-z0-9]_[a-z0-9]|[a-z][A-Z]")

    /** An error about something in the conversation or the tools (`messages.3.content.0…`, `tools[2].function…`). */
    private val CONTENT = Regex("""^\W*(?:body\.)?(?:messages|input|contents|tools|system)[.\[]""", RegexOption.IGNORE_CASE)

    private val WRONG = Regex(
        """unrecogni[sz]ed|unknown|unsupported|support|allowed|permitted|forbidden|extra|unexpected|invalid|not (?:a )?valid|cannot|can't|""" +
            """must|may only|should be|required|incompatible|deprecated|no such|not (?:found|available|enabled)|accept""",
        RegexOption.IGNORE_CASE,
    )
}
