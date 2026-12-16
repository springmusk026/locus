package dev.locus.core.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** What a schema accepts, in the few words an error names it with. */
internal object SchemaLabels {
    /**
     * What [schema] accepts, in a few words: `integer`, `string (date)`, `object`, `one of "a", "b"`; the
     * branches of an `anyOf`/`oneOf` each in turn, so `Optional[int]` reads `integer or null`.
     */
    fun label(schema: JsonObject, root: JsonObject, depth: Int = 0): List<String> {
        val s = SchemaValues.resolveRef(schema, root) ?: return listOf("anything")
        return s["const"]?.let { listOf(it.toString()) } ?: typedLabel(s) ?: branchLabels(s, root, depth) ?: listOf(shape(s))
    }

    private fun typedLabel(s: JsonObject): List<String>? {
        val enum = (s["enum"] as? JsonArray)?.let { e -> "one of ${e.joinToString(", ").take(SchemaValues.ENUM_CHARS)}" }
        val format = (s["format"] as? JsonPrimitive)?.contentOrNull?.let { " ($it)" }.orEmpty()
        val named = SchemaValues.types(s).map { if (it == "string") "string$format" else it }
        return when {
            named.isEmpty() -> enum?.let { listOf(it) }
            enum == null -> named
            else -> listOf(named.joinToString(" or ") + " ($enum)")
        }
    }

    private fun branchLabels(s: JsonObject, root: JsonObject, depth: Int): List<String>? =
        if (depth >= 2) {
            null
        } else {
            listOf("anyOf", "oneOf").firstNotNullOfOrNull { key -> (s[key] as? JsonArray)?.mapNotNull { it as? JsonObject }?.takeIf { it.isNotEmpty() } }
                ?.flatMap { label(it, root, depth + 1) }?.distinct()
        }

    private fun shape(s: JsonObject): String = when {
        s["properties"] != null -> "object"
        s["items"] != null -> "array"
        else -> "anything"
    }
}
