package dev.locus.core.data.mcp

import io.ktor.client.request.HttpRequestBuilder
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Base64

/**
 * The arguments a server of the 2026-07-28 protocol wants repeated as HTTP headers: a parameter marked `x-mcp-header`
 * goes out as `Mcp-Param-<name>` too, and the server refuses the call without it
 * (https://modelcontextprotocol.io/specification/2026-07-28/basic/transports/streamable-http). The Kotlin SDK leaves
 * this to its user. Only over HTTP, and only to the connector's own server.
 */
internal object McpParamHeaders {
    private const val MARK = "x-mcp-header"
    private const val PREFIX = "Mcp-Param-"
    private const val CALL = "tools/call"
    private val TYPES = setOf("string", "integer", "boolean")
    private val NAME = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")

    /** Keywords whose value is an object of schemas, and those whose value is a schema or a list of them. */
    private val NAMED = setOf("properties", "patternProperties", "dependentSchemas", "\$defs", "definitions")
    private val NESTED = setOf(
        "items", "prefixItems", "contains", "additionalProperties", "unevaluatedItems", "unevaluatedProperties", "propertyNames",
        "oneOf", "anyOf", "allOf", "not", "if", "then", "else",
    )

    /** The header of each marked parameter of [tool], by the parameter's path; null when a mark breaks the rules, and the tool can't be used. */
    fun of(tool: McpTool): Map<List<String>, String>? {
        val schema = JsonObject(listOfNotNull(tool.inputSchema.properties?.let { "properties" to it }, tool.inputSchema.defs?.let { "\$defs" to it }).toMap())
        val found = reachable(schema, emptyList())
        val valid = found.all { (_, at) -> NAME.matches(at[MARK].text().orEmpty()) && at["type"].text() in TYPES }
        val headers = found.associate { (path, at) -> path to at[MARK].text().orEmpty() }
        return headers.takeIf { valid && found.size == marks(schema) && headers.values.distinctBy { it.lowercase() }.size == found.size }
    }

    /** The marked parameters reached through `properties` alone, with their schemas. */
    private fun reachable(schema: JsonObject, path: List<String>): List<Pair<List<String>, JsonObject>> =
        (schema["properties"] as? JsonObject).orEmpty().flatMap { (name, value) ->
            val at = value as? JsonObject ?: return@flatMap emptyList()
            listOfNotNull((path + name to at).takeIf { MARK in at }) + reachable(at, path + name)
        }

    /** Every mark in [schema], wherever it is. */
    private fun marks(schema: JsonElement?): Int = when (schema) {
        is JsonArray -> schema.sumOf(::marks)
        is JsonObject -> schema.entries.sumOf { (key, value) ->
            when (key) {
                MARK -> 1
                in NAMED -> (value as? JsonObject)?.values.orEmpty().sumOf(::marks)
                in NESTED -> marks(value)
                else -> 0
            }
        }
        else -> 0
    }

    /** Adds the headers to [request] when it's a call, as the SDK built it, of one of [tools]. */
    fun add(request: HttpRequestBuilder, tools: () -> List<McpTool>) {
        // The SDK names the method in a header on the new protocol only; older servers never see any of this.
        val params = (request.body as? String)?.takeIf { request.headers["Mcp-Method"] == CALL }
            ?.let { (Json.parseToJsonElement(it) as? JsonObject)?.get("params") as? JsonObject } ?: return
        val headers = tools().firstOrNull { it.name == params["name"].text() }?.let(::of).orEmpty()
        headers.forEach { (path, header) -> value(params["arguments"], path)?.let { request.headers.append(PREFIX + header, encode(it)) } }
    }

    private fun value(arguments: JsonElement?, path: List<String>): String? =
        (path.fold(arguments) { at, name -> (at as? JsonObject)?.get(name) } as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

    /** [value] as a header can carry it: plain printable ASCII as it is, the rest (and what looks encoded already) in Base64. */
    internal fun encode(value: String): String {
        val plain = value.all { it == '\t' || it in ' '..'~' } && value.trim() == value && !(value.startsWith("=?base64?") && value.endsWith("?="))
        return if (plain) value else "=?base64?${Base64.getEncoder().encodeToString(value.encodeToByteArray())}?="
    }

    private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
}
