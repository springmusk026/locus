package dev.locus.core.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * [JsonSchemas.problems]'s checker. Each problem names the path, what's expected and what was sent, and,
 * when Locus can work it out from the model's own value, the exact thing to send instead:
 * `arguments.limit: expected integer, got string "5". Send {"limit": 5}`.
 */
internal object SchemaCheck {
    private const val MAX_DEPTH = 12
    private const val MAX_ITEMS_CHECKED = 50

    fun check(schema: JsonObject, value: JsonElement, path: String, root: JsonObject, out: MutableList<String>, depth: Int) {
        // A ref that can't be followed: this value is unknown, the server decides. Its neighbours are still checked.
        val s = (if (depth > MAX_DEPTH || out.size >= JsonSchemas.MAX_PROBLEMS) null else SchemaValues.resolveRef(schema, root)) ?: return
        if (value is JsonNull && nullAllowed(s)) return
        if (typeOk(s, value, path, root, out) && choices(s, value, path, root, out, depth)) {
            (s["allOf"] as? JsonArray)?.forEach { b -> (b as? JsonObject)?.let { check(it, value, path, root, out, depth + 1) } }
            inside(s, value, path, root, out, depth)
        }
    }

    private fun nullAllowed(s: JsonObject): Boolean {
        val types = SchemaValues.types(s)
        return types.isEmpty() || "null" in types || (s["nullable"] as? JsonPrimitive)?.booleanOrNull == true
    }

    private fun typeOk(s: JsonObject, value: JsonElement, path: String, root: JsonObject, out: MutableList<String>): Boolean {
        val types = SchemaValues.types(s)
        val ok = types.isEmpty() || types.any { SchemaValues.matches(it, value) }
        if (!ok) out += SchemaFixes.mismatch(s, value, path, root)
        return ok
    }

    private fun inside(s: JsonObject, value: JsonElement, path: String, root: JsonObject, out: MutableList<String>, depth: Int) {
        when (value) {
            is JsonObject -> obj(s, value, path, root, out, depth)
            is JsonArray -> (s["items"] as? JsonObject)?.let { items ->
                value.take(MAX_ITEMS_CHECKED).forEachIndexed { i, item -> check(items, item, "$path[$i]", root, out, depth + 1) }
            }
            else -> Unit
        }
    }

    /** `enum`, `const`, `anyOf` and `oneOf`; false when one failed (its problem is added) and the value isn't looked into further. */
    private fun choices(s: JsonObject, value: JsonElement, path: String, root: JsonObject, out: MutableList<String>, depth: Int): Boolean =
        enumOk(s, value, path, root, out) && constOk(s, value, path, out) && boundsOk(s, value, path, out) &&
            listOf("anyOf", "oneOf").all { key -> branchesOk(s, s[key], value, path, root, out, depth) }

    /** Numeric, length and item-count bounds ([dev.locus.core.llm.SchemaBounds]), also those a strict schema carried only in words. */
    private fun boundsOk(s: JsonObject, value: JsonElement, path: String, out: MutableList<String>): Boolean {
        val broken = dev.locus.core.llm.SchemaBounds.broken(s, value)
        if (broken != null) out += "$path: $broken"
        return broken == null
    }

    private fun enumOk(s: JsonObject, value: JsonElement, path: String, root: JsonObject, out: MutableList<String>): Boolean {
        val allowed = (s["enum"] as? JsonArray)?.takeIf { it.isNotEmpty() }
        val ok = allowed == null || allowed.any { SchemaValues.same(it, value) }
        if (!ok) out += "$path: expected one of ${allowed.orEmpty().joinToString(", ").take(SchemaValues.ENUM_CHARS)}, got $value" + SchemaFixes.send(path, SchemaFixes.fix(s, value, root))
        return ok
    }

    private fun constOk(s: JsonObject, value: JsonElement, path: String, out: MutableList<String>): Boolean {
        val c = s["const"]
        val ok = c == null || SchemaValues.same(c, value)
        if (!ok) out += "$path: expected $c, got $value"
        return ok
    }

    private fun branchesOk(s: JsonObject, list: JsonElement?, value: JsonElement, path: String, root: JsonObject, out: MutableList<String>, depth: Int): Boolean {
        val branches = (list as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        if (branches.isEmpty() || branches.any { JsonSchemas.fits(it, value, root) }) return true
        // One branch of the value's own type: its problems say more than "none of the branches fit".
        val sameType = branches.filter { b -> SchemaValues.resolveRef(b, root)?.let { r -> SchemaValues.types(r).any { SchemaValues.matches(it, value) } } == true }
        if (sameType.size == 1 && (value is JsonObject || value is JsonArray)) check(sameType.single(), value, path, root, out, depth + 1) else out += SchemaFixes.mismatch(s, value, path, root)
        return false
    }

    private fun obj(s: JsonObject, value: JsonObject, path: String, root: JsonObject, out: MutableList<String>, depth: Int) {
        val props = s["properties"] as? JsonObject ?: JsonObject(emptyMap())
        (s["required"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.filter { value[it] == null || value[it] is JsonNull && !allowsNull(props[it] as? JsonObject, root) }
            ?.forEach { out += "$path.$it: missing, and it's required (${SchemaFixes.about(props[it] as? JsonObject, root)})" }
        val extra = s["additionalProperties"]
        for ((key, v) in value) {
            val declared = props[key] as? JsonObject
            when {
                declared != null -> check(declared, v, "$path.$key", root, out, depth + 1)
                extra is JsonPrimitive && extra.booleanOrNull == false -> out += SchemaFixes.unknown(path, key, props.keys)
                extra is JsonObject -> check(extra, v, "$path.$key", root, out, depth + 1)
            }
        }
    }

    private fun allowsNull(schema: JsonObject?, root: JsonObject): Boolean =
        schema?.let { SchemaValues.resolveRef(it, root) }?.let(::nullAllowed) ?: true
}
