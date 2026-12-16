package dev.locus.core.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * JSON Schemas written by others (MCP servers): shortened for the model without losing what it needs to
 * call the tool right, and checked against arguments before a call goes out. Anthropic's tool-use
 * guidance and its "advanced tool use" tests (complex parameters from 72% to 90% with examples) show
 * the schema details matter; docs/design/tool-discovery.md has the sources.
 */
object JsonSchemas {
    /** Keys kept in a compact schema: the ones that say what a valid value is. Titles, `$schema`, `$id` and the like go. */
    private val KEPT = setOf(
        "type", "description", "properties", "required", "enum", "const", "items", "anyOf", "oneOf", "allOf", "default",
        "format", "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum", "minLength", "maxLength", "minItems", "maxItems",
        "pattern", "additionalProperties", "\$ref", "\$defs", "definitions", "nullable", "examples",
    )

    /** Longest description kept on an argument (a tool's own description is shortened by the caller). */
    const val ARGUMENT_DESCRIPTION_CHARS = 300

    /** At most this many examples are kept for one value. */
    private const val EXAMPLES = 2

    /**
     * [schema] with only the keys that describe valid values, argument descriptions cut to
     * [ARGUMENT_DESCRIPTION_CHARS], and at most [EXAMPLES] examples, all the way down: nested objects,
     * array items, `anyOf`/`oneOf`/`allOf` branches and `$defs` keep their own structure.
     */
    fun compact(schema: JsonObject): JsonObject = JsonObject(
        buildMap {
            for ((key, value) in schema) {
                if (key !in KEPT) continue
                put(
                    key,
                    when (key) {
                        "description" -> (value as? JsonPrimitive)?.contentOrNull?.let { JsonPrimitive(shorten(it, ARGUMENT_DESCRIPTION_CHARS)) } ?: value
                        "properties", "\$defs", "definitions" -> (value as? JsonObject)?.let { props ->
                            JsonObject(props.mapValues { (_, p) -> (p as? JsonObject)?.let(::compact) ?: p })
                        } ?: value
                        "items", "additionalProperties" -> (value as? JsonObject)?.let(::compact) ?: value
                        "anyOf", "oneOf", "allOf" -> (value as? JsonArray)?.let { JsonArray(it.map { b -> (b as? JsonObject)?.let(::compact) ?: b }) } ?: value
                        "examples" -> (value as? JsonArray)?.let { JsonArray(it.take(EXAMPLES)) } ?: value
                        else -> value
                    },
                )
            }
        },
    )

    private fun shorten(text: String, max: Int): String {
        val clean = text.trim().replace(Regex("\\s+"), " ")
        return if (clean.length <= max) clean else clean.take(max - 1).trimEnd() + "…"
    }

    /**
     * What's wrong with [value] for [schema], one line each, at most [MAX_PROBLEMS]; empty when it fits.
     * Checks the common part of JSON Schema: types (one or a list), required and unknown properties
     * (`additionalProperties: false`), enums and consts, nested objects, array items, `anyOf`/`oneOf`
     * (fits at least one branch) and local `$ref`s (`$defs` and draft-07 `definitions`). Anything it doesn't
     * understand, a ref it can't follow included, counts as fitting for that value: the server decides.
     * Each line names the value sent and, where it can be worked out, what to send instead ([SchemaCheck]).
     */
    fun problems(schema: JsonObject, value: JsonElement): List<String> {
        val out = mutableListOf<String>()
        SchemaCheck.check(schema, value, "arguments", schema, out, depth = 0)
        return out.take(MAX_PROBLEMS)
    }

    /** [value] with exact, safe type fixes for [schema] ([SchemaCoercion]): `"5"` becomes 5 for an integer, and so on. */
    fun coerce(schema: JsonObject, value: JsonElement): Coerced = SchemaCoercion.coerce(schema, value)

    /** The argument fields an error from Locus's checks names (`limit`, `page.size`); empty for any other text. */
    fun failedFields(errorText: String): List<String> =
        (FIELD.findAll(errorText).map { it.groupValues[1] } + BUILT_IN.findAll(errorText).map { it.groupValues[1] }).distinct().toList()

    private val FIELD = Regex("""(?:^|\n)\s*(?:- )?arguments\.([A-Za-z0-9_$\-.\[\]]+?)(?::| isn't| is required| must)""")
    private val BUILT_IN = Regex("""Argument '([^']+)'""")

    /** Whether [value] fits [schema] (refs resolved against [root]). */
    internal fun fits(schema: JsonObject, value: JsonElement, root: JsonObject): Boolean {
        val out = mutableListOf<String>()
        SchemaCheck.check(schema, value, "v", root, out, depth = 0)
        return out.isEmpty()
    }

    const val MAX_PROBLEMS = 6
}
