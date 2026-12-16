package dev.locus.core.agent

import dev.locus.core.llm.LlmJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** How [SchemaCheck]'s problems are worded: the value sent, what's expected, and the fix when Locus can work it out. */
internal object SchemaFixes {
    private const val DESCRIPTION_CHARS = 80

    fun unknown(path: String, key: String, known: Set<String>): String {
        fun plain(k: String) = k.lowercase().replace("_", "").replace("-", "")
        val near = known.firstOrNull { plain(it) == plain(key) }?.let { " Did you mean ${JsonPrimitive(it)}?" }.orEmpty()
        return "$path.$key isn't an argument this tool takes" + (if (known.isNotEmpty()) " (it takes: ${known.joinToString()})." else ".") + near
    }

    /** A required argument's type, and its description's start: `string: What to look for`. */
    fun about(schema: JsonObject?, root: JsonObject): String {
        if (schema == null) return "any value"
        val what = SchemaLabels.label(schema, root).joinToString(" or ")
        val description = (SchemaValues.resolveRef(schema, root)?.get("description") as? JsonPrimitive)?.contentOrNull
            ?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() }
            ?.let { if (it.length <= DESCRIPTION_CHARS) it else it.take(DESCRIPTION_CHARS - 1).trimEnd() + "…" }
        return if (description == null) what else "$what: $description"
    }

    fun mismatch(s: JsonObject, value: JsonElement, path: String, root: JsonObject): String =
        "$path: expected ${SchemaLabels.label(s, root).joinToString(" or ")}, got ${SchemaValues.describe(value)}" + send(path, fix(s, value, root)) +
            hint(s, value, root)

    fun send(path: String, value: JsonElement?): String = value?.let { ". Send ${SchemaValues.snippet(path, it)}" }.orEmpty()

    private val NUMERIC = Regex("\\s*-?[0-9]+([.,][0-9]+)?([eE][+-]?[0-9]+)?\\s*")

    /** A number in quotes that can't be converted exactly ("5.5" for an integer): what kind of number to send. */
    private fun hint(s: JsonObject, value: JsonElement, root: JsonObject): String {
        val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
        val numeric = text != null && NUMERIC.matches(text) && fix(s, value, root) == null
        val wanted = if (numeric) SchemaLabels.label(s, root) else emptyList()
        return when {
            "integer" in wanted -> ". Send a whole number without quotes"
            "number" in wanted -> ". Send a number without quotes, with a dot for decimals"
            else -> ""
        }
    }

    /**
     * The value to send instead of [value], worked out from it: an exact conversion ([SchemaCoercion]), a number
     * or boolean as a plain string, JSON text as the object or array it holds, an enum member that differs only
     * in case. Null when there's no such value.
     */
    fun fix(s: JsonObject, value: JsonElement, root: JsonObject): JsonElement? {
        val p = (value as? JsonPrimitive)?.takeIf { it !is JsonNull }
        return SchemaCoercion.fixed(s, value, root) ?: when {
            p == null -> null
            !p.isString -> asString(p, flatten(s, root))
            else -> fromText(p.content, flatten(s, root))
        }
    }

    /** A number or boolean as the plain string a string argument wants. */
    private fun asString(p: JsonPrimitive, options: List<JsonObject>): JsonElement? =
        JsonPrimitive(p.content).takeIf { options.any { o -> SchemaValues.types(o) == listOf("string") && PLAIN_STRING.none { it in o } } }

    /** JSON text holding the object or array the argument wants, or an enum member that differs only in case. */
    private fun fromText(text: String, options: List<JsonObject>): JsonElement? {
        val parsed = runCatching { LlmJson.parseToJsonElement(text) }.getOrNull()?.takeIf { it is JsonObject || it is JsonArray }
        return parsed?.takeIf { v -> options.any { o -> SchemaValues.types(o).any { SchemaValues.matches(it, v) } } }
            ?: options.firstNotNullOfOrNull { o ->
                (o["enum"] as? JsonArray)?.firstOrNull { it is JsonPrimitive && it.isString && it.content.equals(text, ignoreCase = true) }
            }
    }

    /** A string schema with any of these says more than "a string": a number isn't simply quoted to fit it. */
    private val PLAIN_STRING = setOf("format", "pattern", "enum", "const")

    /** [s] and its `anyOf`/`oneOf` branches, refs followed, one level deep. */
    private fun flatten(s: JsonObject, root: JsonObject): List<JsonObject> {
        val branches = listOf("anyOf", "oneOf").flatMap { k -> (s[k] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty() }
        return listOf(s) + branches.mapNotNull { SchemaValues.resolveRef(it, root) }
    }
}
