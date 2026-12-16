package dev.locus.core.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal

/**
 * JSON Schema's numeric, length and item-count bounds in plain words, and whether a value keeps them. Used where a
 * strict schema can't carry a bound (moved into the description, as Anthropic's SDKs do) and by Locus's own check
 * of a call against the tool's original schema, so the bound still holds.
 */
object SchemaBounds {
    val NUMBER = listOf("minimum", "exclusiveMinimum", "maximum", "exclusiveMaximum", "multipleOf")
    val STRING = listOf("minLength", "maxLength")
    val ARRAY = listOf("minItems", "maxItems")
    val ALL = NUMBER + STRING + ARRAY

    /** ±(2^53 − 1): zod 4 puts these on every `.int()`; they say nothing a JSON integer doesn't. */
    private val SAFE = BigDecimal("9007199254740991")

    /**
     * The bounds among [keys] of [schema] as one sentence: "Must be at least 1 and at most 20.", "Must have at most 3
     * items."; null when there are none worth saying (zod's ±(2^53 − 1) sentinels and non-numeric values are left out).
     */
    fun sentence(schema: JsonObject, keys: Collection<String> = ALL): String? {
        val bounds = keys.filter { it in schema }.mapNotNull { k -> number(schema[k])?.let { n -> phrase(k, n)?.let { k to n } } }
        val last = bounds.lastOrNull() ?: return null
        val verb = if (last.first in ARRAY) "have" else "be"
        return "Must $verb ${bounds.joinToString(" and ") { (k, n) -> phrase(k, n).orEmpty() }}${unit(last.first, last.second)}."
    }

    /** The first bound of [schema] that [value] breaks, as "must be at least 1, got 0"; null when it keeps them all. */
    fun broken(schema: JsonObject, value: JsonElement): String? {
        val m = measure(value)
        val key = m?.let { (keys, v) -> keys.firstOrNull { k -> number(schema[k])?.let { n -> !keeps(k, n, v) } == true } }
        val n = key?.let { number(schema[it]) }
        return if (m == null || key == null || n == null) {
            null
        } else {
            val got = m.second.toPlainString() + unit(key, m.second).removeSuffix(" long")
            "must ${if (key in ARRAY) "have" else "be"} ${phrase(key, n) ?: "$key ${n.toPlainString()}"}${unit(key, n)}, got $got"
        }
    }

    /** The keywords that bound [value]'s kind, and its size: its value, its length in characters, its item count. */
    private fun measure(value: JsonElement): Pair<List<String>, BigDecimal>? = when {
        value is JsonArray -> ARRAY to BigDecimal(value.size)
        value !is JsonPrimitive || value is JsonNull -> null
        value.isString -> STRING to BigDecimal(value.content.codePointCount(0, value.content.length))
        else -> value.content.toBigDecimalOrNull()?.let { NUMBER to it }
    }

    private fun keeps(key: String, n: BigDecimal, v: BigDecimal): Boolean = when (key) {
        "minimum", "minLength", "minItems" -> v >= n
        "maximum", "maxLength", "maxItems" -> v <= n
        "exclusiveMinimum" -> v > n
        "exclusiveMaximum" -> v < n
        "multipleOf" -> n.signum() == 0 || v.remainder(n).signum() == 0
        else -> true
    }

    private fun phrase(key: String, n: BigDecimal): String? {
        val text = n.stripTrailingZeros().toPlainString()
        return when (key) {
            "minimum" -> "at least $text".takeIf { n > -SAFE }
            "maximum" -> "at most $text".takeIf { n < SAFE }
            "exclusiveMinimum" -> "greater than $text".takeIf { n > -SAFE }
            "exclusiveMaximum" -> "less than $text".takeIf { n < SAFE }
            "multipleOf" -> "a multiple of $text"
            "minLength", "minItems" -> "at least $text"
            "maxLength", "maxItems" -> "at most $text"
            else -> null
        }
    }

    /** What a length or count is counted in, after its last number: " characters long", " item". */
    private fun unit(key: String, n: BigDecimal): String {
        val one = n.compareTo(BigDecimal.ONE) == 0
        return when (key) {
            in STRING -> if (one) " character long" else " characters long"
            in ARRAY -> if (one) " item" else " items"
            else -> ""
        }
    }

    private fun number(e: JsonElement?): BigDecimal? = (e as? JsonPrimitive)?.takeIf { it !is JsonNull && !it.isString }?.content?.toBigDecimalOrNull()
}
