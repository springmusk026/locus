package dev.locus.core.data.backup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * JSON in a command line (`--config '{"apiKey": "…"}'`), as a backup without keys keeps it (#827). It's parsed, not
 * matched: a member under a credential's name ([KeyNames]) loses its value, everything inside it included; under an
 * ambiguous one, anything but a mode such as `none`; a `command` and `args` pair (another MCP server's) is cleaned as
 * a command line; every other string is read as an argument would be (a header, an address, a key-shaped word).
 * Numbers and booleans under other names, and the names themselves, stay. Text that doesn't parse is the caller's to
 * leave out.
 */
internal object JsonSecrets {
    private val removed = JsonPrimitive(ConnectorAddresses.REMOVED)

    /** [text] cleaned, written compactly when anything changed; null when it isn't JSON. */
    fun clean(text: String, depth: Int): String? {
        val parsed = runCatching { Json.parseToJsonElement(text) }.getOrNull() ?: return null
        val cleaned = element(parsed, NameKind.PLAIN, depth)
        return if (cleaned == parsed) text else cleaned.toString()
    }

    /** [e], found under a name of [kind], cleaned. */
    fun element(e: JsonElement, kind: NameKind, depth: Int): JsonElement = when (e) {
        is JsonObject -> obj(e, kind, depth)
        is JsonArray -> JsonArray(e.map { element(it, kind, depth) })
        is JsonPrimitive -> primitive(e, kind, depth)
    }

    private fun obj(o: JsonObject, kind: NameKind, depth: Int): JsonObject {
        val commandLine = if (kind == NameKind.PLAIN) commandLine(o, depth) else emptyMap()
        return JsonObject(
            o.mapValues { (name, value) ->
                commandLine[name] ?: element(value, if (kind == NameKind.KEY) NameKind.KEY else KeyNames.of(name), depth)
            },
        )
    }

    /** An object's `command` (a string) and `args` (strings), cleaned together as a server's command line. */
    private fun commandLine(o: JsonObject, depth: Int): Map<String, JsonElement> {
        val command = (o["command"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val args = (o["args"] as? JsonArray)?.takeIf { list -> list.all { it is JsonPrimitive && it.isString } }?.map { (it as JsonPrimitive).content }
        if (command == null && args == null) return emptyMap()
        val (cleanCommand, cleanArgs) = CommandLineSecrets.local(command, args.orEmpty(), depth + 1)
        return buildMap {
            cleanCommand?.let { put("command", JsonPrimitive(it)) }
            if (args != null) put("args", JsonArray(cleanArgs.map(::JsonPrimitive)))
        }
    }

    private fun primitive(p: JsonPrimitive, kind: NameKind, depth: Int): JsonElement = when {
        p is JsonNull || (!p.isString && p.content in BOOLEANS) -> p
        kind != NameKind.PLAIN && !p.isString -> removed
        kind != NameKind.PLAIN -> JsonPrimitive(ValueSecrets(depth, strictJson = true).under(kind, p.content))
        p.isString -> JsonPrimitive(CommandLineSecrets.arg(p.content, depth + 1))
        else -> p
    }

    private val BOOLEANS = setOf("true", "false")
}
