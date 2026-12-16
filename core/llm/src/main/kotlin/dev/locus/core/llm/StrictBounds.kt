package dev.locus.core.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** The bounds Anthropic's strict mode refuses, moved into words for [StrictSchema.anthropic]. */
internal object StrictBounds {
    /** Values that are data, not schemas: never looked into. */
    private val DATA = setOf("enum", "const", "default", "required", "examples")

    /**
     * [e] with the bounds Anthropic's strict mode doesn't take moved into each schema's description, in words ("Must be at
     * least 1 and at most 20."), as Anthropic's own SDKs do (structured-outputs, "How SDK transformation works"). zod's
     * ±(2^53 − 1) sentinels go without a word. Locus's own check still holds every call to the tool's original schema
     * ([SchemaBounds.broken]), so the bound isn't lost, only no longer enforced by the grammar.
     */
    fun relax(e: JsonElement): JsonElement = when (e) {
        is JsonArray -> JsonArray(e.map(::relax))
        is JsonObject -> {
            val inner = e.mapValues { (k, v) ->
                when {
                    k in NAMED && v is JsonObject -> JsonObject(v.mapValues { relax(it.value) })
                    k in DATA -> v
                    else -> relax(v)
                }
            }
            val moved = MOVED.filter { it in inner } - (if (smallMinItems(inner["minItems"])) setOf("minItems") else emptySet())
            if (moved.isEmpty()) {
                JsonObject(inner)
            } else {
                val own = (inner["description"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                // A description that already says it (pydantic users often write "Must be at least 0.") isn't told twice.
                val words = SchemaBounds.sentence(JsonObject(inner), moved)?.takeUnless { own.contains(it, ignoreCase = true) }
                val said = listOfNotNull((inner["description"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { if (it.endsWith(".")) it else "$it." }, words)
                JsonObject(inner - moved.toSet() + (if (said.isEmpty()) emptyMap() else mapOf("description" to JsonPrimitive(said.joinToString(" ")))))
            }
        }
        else -> e
    }

    /** Bounds Anthropic's strict mode refuses (structured-outputs, "JSON schema limitations"); `minItems` stays when it's 0 or 1. */
    private val MOVED = SchemaBounds.ALL

    /** Keys whose values map names to schemas: the names are data. */
    private val NAMED = setOf("properties", "\$defs", "definitions")

    private fun smallMinItems(e: JsonElement?): Boolean = ((e as? JsonPrimitive)?.longOrNull ?: 2) <= 1
}
