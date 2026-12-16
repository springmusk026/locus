package dev.locus.core.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One safe conversion: [field] (a path below the arguments, `limit`, `page.size`, `ids[0]`) was sent as [from] and goes out as [to], a [type]. */
data class Coercion(val field: String, val from: JsonElement, val to: JsonElement, val type: String)

/** Arguments after [JsonSchemas.coerce]: [value] is what goes out, [changes] what was converted on the way. */
data class Coerced(val value: JsonElement, val changes: List<Coercion>) {
    val changed: Boolean get() = changes.isNotEmpty()

    /**
     * One bracketed Locus line for the end of the call's result, so the model learns without a failed call:
     * `[Locus: sent limit as 5 (integer), not "5". Send integers without quotes.]` Null when nothing changed.
     */
    fun note(): String? {
        if (changes.isEmpty()) return null
        val what = changes.take(MAX_NAMED).joinToString("; ") { "${it.field} as ${short(it.to)} (${it.type}), not ${short(it.from)}" } +
            (if (changes.size > MAX_NAMED) "; and ${changes.size - MAX_NAMED} more" else "")
        val kinds = changes.map { it.type }.distinct().joinToString(" and ") { if (it == "boolean") "booleans" else "${it}s" }
        return "[Locus: sent $what. Send $kinds without quotes.]"
    }

    private companion object {
        const val MAX_NAMED = 4
        const val VALUE_CHARS = 60

        fun short(e: JsonElement): String = e.toString().let { if (it.length <= VALUE_CHARS) it else it.take(VALUE_CHARS - 1) + "…" }
    }
}

/**
 * Exact, safe type fixes for arguments a model sent as strings: `"5"` for an integer, `"2.5"` for a number,
 * `"true"` for a boolean, `"2"` for a numeric enum, following `$ref`s and `anyOf`/`oneOf`/`allOf` branches
 * (`Optional[int]` included), nested objects and array items. Never lossy: `"5.5"` for an integer, `"abc"`,
 * `"05"` stay as sent, and so does any string the schema accepts as a string. The checker then reports
 * what's left ([JsonSchemas.problems]).
 */
internal object SchemaCoercion {
    private const val MAX_DEPTH = 12

    fun coerce(schema: JsonObject, value: JsonElement): Coerced {
        val changes = mutableListOf<Coercion>()
        val out = at(schema, value, "", schema, changes, 0)
        return Coerced(out, changes)
    }

    private fun at(schema: JsonObject, value: JsonElement, path: String, root: JsonObject, changes: MutableList<Coercion>, depth: Int): JsonElement {
        val s = (if (depth > MAX_DEPTH) null else SchemaValues.resolveRef(schema, root)) ?: return value
        return branches(s, value, path, root, changes, depth) ?: own(s, value, path, root, changes, depth)
    }

    /** [value] under [s] itself: its `allOf`, then a conversion of a string, else what's inside an object or array. */
    private fun own(s: JsonObject, value: JsonElement, path: String, root: JsonObject, changes: MutableList<Coercion>, depth: Int): JsonElement {
        var v = value
        (s["allOf"] as? JsonArray)?.forEach { b -> (b as? JsonObject)?.let { v = at(it, v, path, root, changes, depth + 1) } }
        val sent = (v as? JsonPrimitive)?.takeIf { it.isString }
        val converted = sent?.let { primitive(s, it) }?.also { (to, type) -> changes += Coercion(path, sent, to, type) }?.first
        return converted ?: inside(s, v, path, root, changes, depth)
    }

    private fun inside(s: JsonObject, v: JsonElement, path: String, root: JsonObject, changes: MutableList<Coercion>, depth: Int): JsonElement = when (v) {
        is JsonObject -> {
            val props = s["properties"] as? JsonObject
            val extra = s["additionalProperties"] as? JsonObject
            JsonObject(
                v.mapValues { (key, item) ->
                    val sub = props?.get(key) as? JsonObject ?: extra
                    if (sub == null) item else at(sub, item, join(path, key), root, changes, depth + 1)
                },
            )
        }
        is JsonArray -> (s["items"] as? JsonObject)?.let { items ->
            JsonArray(v.mapIndexed { i, item -> at(items, item, "$path[$i]", root, changes, depth + 1) })
        } ?: v
        else -> v
    }

    /**
     * An `anyOf`/`oneOf`: the first branch the value already fits (nested fixes still apply inside it), else
     * the first branch a conversion makes it fit, else the value as it is. Null when the schema has no branches.
     */
    private fun branches(s: JsonObject, value: JsonElement, path: String, root: JsonObject, changes: MutableList<Coercion>, depth: Int): JsonElement? {
        val options = listOf("anyOf", "oneOf").firstNotNullOfOrNull { key -> (s[key] as? JsonArray)?.mapNotNull { it as? JsonObject }?.takeIf { it.isNotEmpty() } }
            ?: return null
        // A branch the value already fits wins, so a string a branch accepts as a string stays one. An object or
        // array that fits none goes into the first branch of its type, where fixes inside it may make it fit.
        val fitting = options.firstOrNull { JsonSchemas.fits(it, value, root) }
            ?: options.takeIf { value is JsonObject || value is JsonArray }
                ?.firstOrNull { b -> SchemaValues.resolveRef(b, root)?.let { r -> SchemaValues.types(r).any { SchemaValues.matches(it, value) } } == true }
        return if (fitting != null) at(fitting, value, path, root, changes, depth + 1) else converted(options, value, path, root, changes, depth) ?: value
    }

    private fun converted(options: List<JsonObject>, value: JsonElement, path: String, root: JsonObject, changes: MutableList<Coercion>, depth: Int): JsonElement? =
        options.firstNotNullOfOrNull { b ->
            val tried = mutableListOf<Coercion>()
            val v = at(b, value, path, root, tried, depth + 1)
            if (tried.isNotEmpty() && JsonSchemas.fits(b, v, root)) v.also { changes += tried } else null
        }

    /** The exact value a string stands for under [s], when [s] doesn't take strings: by type, or a numeric enum member. */
    private fun primitive(s: JsonObject, v: JsonPrimitive): Pair<JsonElement, String>? {
        val types = SchemaValues.types(s)
        val enum = s["enum"] as? JsonArray
        val takesString = "string" in types || enum?.any { it is JsonPrimitive && it.isString } == true
        if (takesString || (types.isEmpty() && enum == null)) return null
        return types.ifEmpty { listOf("number") }.firstNotNullOfOrNull { type ->
            SchemaValues.convert(v.content, type)?.let { to ->
                if (enum == null) to to type else enum.firstOrNull { SchemaValues.same(it, to) }?.let { member -> member to type }
            }
        }
    }

    /** The exact fix for [value] under [schema] (refs against [root]), when one makes it fit; null otherwise. */
    fun fixed(schema: JsonObject, value: JsonElement, root: JsonObject): JsonElement? {
        val changes = mutableListOf<Coercion>()
        val v = at(schema, value, "", root, changes, 0)
        return v.takeIf { changes.isNotEmpty() && JsonSchemas.fits(schema, it, root) }
    }

    private fun join(path: String, key: String) = if (path.isEmpty()) key else "$path.$key"
}
