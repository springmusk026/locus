package dev.locus.core.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Whether a 400 or 422 body refuses one of the request's optional fields by name: the field is named as
 * unknown, unsupported or not allowed in the same sentence ("Unrecognized request argument supplied:
 * stream_options", "Unknown name \"cache_control\"", a pydantic `extra_forbidden` at `body.session_id`), or
 * named in the error's `param` with such a word in its message or code. Only then do the adapters send the
 * request again without the field and remember the refusal ([RejectedFields]).
 *
 * The error is read where servers put it: OpenAI's `error`, FastAPI's `detail` list, Mistral's `message` object
 * holding that list, OpenRouter's `error.metadata.raw` (the upstream provider's error, JSON or text), and a printed
 * pydantic `ValidationError`, whose field is on one line and its error indented on the next.
 *
 * An empty or generic body never counts, and neither does one that only mentions the field: servers that echo
 * the request back in a validation error (FastAPI's `input`, pydantic's printed `input_value`) about something
 * else would otherwise lose the field for every later request.
 */
internal object FieldRefusal {
    /** Whether [body] refuses one of [fields] (exact names, such as `stream_options`). */
    fun names(body: String, fields: Collection<String>): Boolean {
        val patterns = fields.map { Regex("""(?<![A-Za-z0-9_])${Regex.escape(it)}(?![A-Za-z0-9_])""", RegexOption.IGNORE_CASE) }
        return refuses(body) { clause -> patterns.any { it.containsMatchIn(clause) } }
    }

    /**
     * Whether a sentence of [body]'s error that [names] a field also says it is refused. With [values], a refused
     * value counts too ("Input should be 'low', 'medium' or 'high'", "must be one of"): for a per-level setting such
     * as the effort, which is left out for that level only.
     */
    fun refuses(body: String, values: Boolean = false, names: (String) -> Boolean): Boolean =
        sentences(body).any { names(it) && (REFUSAL.containsMatchIn(it) || (values && VALUE_REFUSAL.containsMatchIn(it))) }

    /** [body]'s own sentences, without anything it echoes back, for [AddedFieldRefusal]. */
    fun sentences(body: String): List<String> = statements(body).flatMap(::clauses)

    /**
     * The error's own words, without anything it echoes back: OpenAI-style `error.param` joined to its
     * `message` and `code`, each pydantic `detail` entry's `loc`, `msg` and `type` (not its `input`), a plain
     * `error`, `message` or `detail` string, or the whole body when it isn't JSON.
     */
    private fun statements(body: String): List<String> {
        val root = if (body.isBlank()) null else runCatching { LlmJson.parseToJsonElement(body) }.getOrElse { JsonPrimitive(body) }
        return when (root) {
            null -> emptyList()
            is JsonPrimitive -> listOf(root.content)
            is JsonArray -> (root.firstOrNull() as? JsonObject)?.let(::statementsOf).orEmpty()
            is JsonObject -> statementsOf(root)
        }
    }

    private fun statementsOf(obj: JsonObject): List<String> {
        val error = obj["error"] as? JsonObject
        val detail = obj["detail"] as? JsonArray
        val message = obj["message"] as? JsonObject
        return when {
            error != null -> errorStatements(error)
            detail != null -> detail.mapNotNull { it as? JsonObject }.map(::detailStatement)
            message != null -> statementsOf(message)
            else -> listOfNotNull(obj.text("error"), obj.text("message"), obj.text("detail"))
        }
    }

    /** An `error` object's words, with a `message` object's and an upstream provider's error (`metadata.raw`). */
    private fun errorStatements(error: JsonObject): List<String> {
        val own = listOfNotNull(error.text("param")?.let { "$it:" }, error.text("message"), error.text("code"), error.text("type")).joinToString(" ")
        val nested = (error["message"] as? JsonObject)?.let(::statementsOf).orEmpty()
        val raw = ((error["metadata"] as? JsonObject)?.get("raw") as? JsonPrimitive)?.contentOrNull?.let(::statements).orEmpty()
        return listOf(own) + nested + raw
    }

    /** One pydantic `detail` entry: where (`loc`), what (`msg`, `type`); never its `input`. */
    private fun detailStatement(d: JsonObject): String {
        val loc = (d["loc"] as? JsonArray)?.joinToString(".") { (it as? JsonPrimitive)?.contentOrNull.orEmpty() }.orEmpty()
        return listOfNotNull("$loc:", d.text("msg"), d.text("type")).joinToString(" ")
    }

    /**
     * [text]'s sentences. A printed pydantic error's indented line goes with the field line above it, and the value
     * it echoes (`input_value=…`) is left out.
     */
    private fun clauses(text: String): List<String> =
        text.replace(ECHOED_VALUE, "input_type=").replace(CONTINUED, " ").split(CLAUSE_END).filter { it.isNotBlank() }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }

    /** pydantic's printed echo of the value: `input_value={…}, input_type=dict`. */
    private val ECHOED_VALUE = Regex("""input_value=.*?, input_type=""", RegexOption.DOT_MATCHES_ALL)

    /** A line break followed by indentation: the line goes on the one before (pydantic prints a field's error so). */
    private val CONTINUED = Regex("""\n[ \t]+""")

    /** A refused value of a field ([refuses] with `values`). */
    private val VALUE_REFUSAL = Regex(
        """input should be|must be one of|is not one of|invalid value|unsupported value|literal_error|not a valid|enum_""",
        RegexOption.IGNORE_CASE,
    )

    /** A sentence ends at `.`, `!` or `?` followed by a space, at `;`, or at a line break; field paths keep their dots. */
    private val CLAUSE_END = Regex("""(?<=[.!?])\s+|[;\n]""")

    /** Words that say a field isn't taken; "invalid" only with a field word, since an invalid value is another error. */
    private val REFUSAL = Regex(
        """unrecogni[sz]ed|unknown|unsupported|not supported|isn't supported|not allowed|not permitted|forbidden|""" +
            """extra (?:inputs?|fields?|arguments?|parameters?|properties|keys?)|additional ?properties|""" +
            """unexpected (?:field|parameter|argument|property|key|keyword)|(?:does not|doesn't|do not|don't) (?:support|accept|recogni[sz]e)|""" +
            """cannot find field|no such (?:field|parameter|property)|invalid (?:field|parameter|argument|property|key)""",
        RegexOption.IGNORE_CASE,
    )
}
