package dev.locus.core.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Small builder for the object schemas tools declare. */
class ObjectSchema {
    private class Prop(val name: String, val type: String, val description: String, val required: Boolean, val items: JsonObject? = null)

    private val props = mutableListOf<Prop>()

    fun string(name: String, description: String, required: Boolean = true) = apply { props += Prop(name, "string", description, required) }
    fun integer(name: String, description: String, required: Boolean = false) = apply { props += Prop(name, "integer", description, required) }
    fun boolean(name: String, description: String, required: Boolean = false) = apply { props += Prop(name, "boolean", description, required) }
    fun obj(name: String, description: String, required: Boolean = false) = apply { props += Prop(name, "object", description, required) }

    /** An array whose elements follow the [items] schema. */
    fun array(name: String, description: String, items: JsonObject, required: Boolean = true) =
        apply { props += Prop(name, "array", description, required, items) }

    fun build(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            props.forEach { p ->
                putJsonObject(p.name) {
                    put("type", p.type)
                    put("description", p.description)
                    p.items?.let { put("items", it) }
                }
            }
        }
        putJsonArray("required") { props.filter { it.required }.forEach { add(JsonPrimitive(it.name)) } }
        put("additionalProperties", false)
    }
}

/**
 * Checks arguments against a tool's declared object schema (required keys and primitive types).
 * Needed because streamed tool input is not validated by the provider. Returns an error message
 * for the model, or null when the arguments are acceptable. A wrong type names the value sent and,
 * when it can be worked out from it, what to send instead (the agent loop has already made the exact
 * conversions, see [JsonSchemas.coerce], so what's left here is what the model must change itself).
 */
fun validateArguments(schema: JsonObject, args: JsonObject): String? {
    val properties = schema["properties"] as? JsonObject ?: JsonObject(emptyMap())
    val required = (schema["required"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
    required.filter { args[it] == null || args[it] is JsonNull }.takeIf { it.isNotEmpty() }?.let {
        return "Missing required argument(s): ${it.joinToString()}"
    }
    return args.entries.firstNotNullOfOrNull { (key, value) -> argumentProblem(properties, key, value) }
}

/** What's wrong with argument [key]'s [value], or null when it fits (or its type isn't one Locus checks). */
private fun argumentProblem(properties: JsonObject, key: String, value: JsonElement): String? {
    val declared = properties[key] as? JsonObject
        ?: return "Unknown argument '$key'. This tool takes: ${properties.keys.joinToString().ifEmpty { "no arguments" }}."
    val type = (declared["type"] as? JsonPrimitive)?.contentOrNull
    val fits = type == null || value is JsonNull || SchemaValues.matches(type, value)
    val problem = if (fits) null else JsonSchemas.problems(buildJsonObject { putJsonObject("properties") { put(key, declared) } }, buildJsonObject { put(key, value) }).firstOrNull()
    return if (fits) null else "Argument '$key': " + (problem?.substringAfter(": ") ?: "expected $type, got ${SchemaValues.describe(value)}")
}

fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
/** [key] as an Int: `5`, `5.0` and `"5"` alike; null when absent, not a whole number, or outside Int's range. */
fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.let { p ->
    p.intOrNull ?: p.content.toBigDecimalOrNull()?.let { d -> runCatching { d.intValueExact() }.getOrNull() }
}
fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
