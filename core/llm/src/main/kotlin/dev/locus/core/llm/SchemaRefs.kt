package dev.locus.core.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** JSON Schema basics shared by Locus's schema checks and the adapters' schema changes. */
object SchemaRefs {
    /** What the local JSON pointer [ref] (`#/$defs/x`, `#/definitions/x`) points to in [root]; null when it isn't local or doesn't resolve. */
    fun pointer(root: JsonObject, ref: String): JsonObject? =
        if (!ref.startsWith("#/")) {
            null
        } else {
            ref.removePrefix("#/").split('/')
                .fold<String, JsonElement?>(root) { node, part -> (node as? JsonObject)?.get(part.replace("~1", "/").replace("~0", "~")) } as? JsonObject
        }

    /** The schema's `type`, one or a list; empty when it has none. */
    fun types(schema: JsonObject): List<String> = when (val t = schema["type"]) {
        is JsonPrimitive -> listOfNotNull(t.contentOrNull)
        is JsonArray -> t.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        else -> emptyList()
    }
}
