package dev.locus.core.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.math.BigDecimal

/** The small pieces [JsonSchemas], its checker and its coercion share: refs, types, exact conversions and how values are worded. */
internal object SchemaValues {
    /** [schema], or what its local `$ref` (`#/$defs/x`, `#/definitions/x`) points to; null for a ref that can't be followed. */
    fun resolveRef(schema: JsonObject, root: JsonObject): JsonObject? {
        val ref = (schema["\$ref"] as? JsonPrimitive)?.contentOrNull ?: return schema
        return if (ref == "#") root else dev.locus.core.llm.SchemaRefs.pointer(root, ref)
    }

    /** The schema's `type`, one or a list; empty when it has none. */
    fun types(schema: JsonObject): List<String> = dev.locus.core.llm.SchemaRefs.types(schema)

    fun matches(type: String, value: JsonElement): Boolean = when (type) {
        "object" -> value is JsonObject
        "array" -> value is JsonArray
        "null" -> value is JsonNull
        else -> {
            val p = value as? JsonPrimitive
            if (p == null || p is JsonNull) type !in PRIMITIVES else primitiveMatches(type, p)
        }
    }

    private val PRIMITIVES = setOf("string", "integer", "number", "boolean")

    private fun primitiveMatches(type: String, p: JsonPrimitive): Boolean = when (type) {
        "string" -> p.isString
        "integer" -> !p.isString && whole(p.content)
        "number" -> !p.isString && p.doubleOrNull != null
        "boolean" -> !p.isString && p.booleanOrNull != null
        else -> true
    }

    /** A whole number however it's written: 5, 5.0, 9007199254740993. */
    private fun whole(text: String): Boolean = text.toLongOrNull() != null || text.toBigDecimalOrNull()?.let { it.stripTrailingZeros().scale() <= 0 } == true

    /** Equal as JSON values: 1 and 1.0 are the same number. */
    fun same(a: JsonElement, b: JsonElement): Boolean {
        val x = number(a)
        val y = number(b)
        return if (x != null && y != null) x.compareTo(y) == 0 else a == b
    }

    private fun number(e: JsonElement): BigDecimal? = (e as? JsonPrimitive)?.takeIf { it !is JsonNull && !it.isString }?.content?.toBigDecimalOrNull()

    /** The largest integer an IEEE double (a JavaScript number) holds exactly: 2^53 − 1. */
    private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L

    private val INTEGER = Regex("-?(0|[1-9][0-9]*)")
    private val NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

    /**
     * The value [text] stands for as [type], only when that is exact: `"5"` is 5 for an integer, `"2.5"` is
     * 2.5 for a number, `"true"`/`"false"` are booleans. Anything else is null: `"5.5"` for an integer, `"05"`,
     * `" 5"`, `"1,5"`, `"yes"`, a decimal a double can't hold exactly, an integer past ±(2^53 − 1).
     */
    fun convert(text: String, type: String): JsonPrimitive? = when (type) {
        // Past ±(2^53 − 1) a server written in JavaScript reads the number rounded: left as sent, for the checker to report.
        "integer" -> if (INTEGER.matches(text)) text.toLongOrNull()?.takeIf { it in -MAX_SAFE_INTEGER..MAX_SAFE_INTEGER }?.let(::JsonPrimitive) else null
        "number" -> when {
            INTEGER.matches(text) -> convert(text, "integer")
            NUMBER.matches(text) -> text.toDouble().takeIf { it.isFinite() && BigDecimal(text).compareTo(BigDecimal(it.toString())) == 0 }?.let(::JsonPrimitive)
            else -> null
        }
        "boolean" -> when (text) {
            "true" -> JsonPrimitive(true)
            "false" -> JsonPrimitive(false)
            else -> null
        }
        else -> null
    }

    /** `string "5"`, `number 5`, `boolean true`, `null`, `an object`, `an array`: the value as an error names it. */
    fun describe(value: JsonElement): String = when {
        value is JsonNull -> "null"
        value is JsonObject -> "an object"
        value is JsonArray -> "an array"
        (value as JsonPrimitive).isString -> "string ${quoted(value.content)}"
        value.booleanOrNull != null -> "boolean ${value.content}"
        else -> "number ${value.content}"
    }

    private const val QUOTED_CHARS = 60

    private fun quoted(text: String): String =
        JsonPrimitive(if (text.length <= QUOTED_CHARS) text else text.take(QUOTED_CHARS - 1) + "…").toString()

    /** What to send at [path]: `{"limit": 5}` for a property, or the value itself for an array item. */
    fun snippet(path: String, value: JsonElement): String {
        val key = path.substringAfterLast('.')
        return if (key.endsWith("]") || '.' !in path) "$value at $path" else "{${JsonPrimitive(key)}: $value}"
    }

    const val ENUM_CHARS = 300
}
