package dev.locus.core.data.backup

import dev.locus.core.agent.AuditRedactor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * JSON as a backup without keys copies it (#847): parsed, its string values cleaned, and written back of the same shape
 * (a string stays a string, keys and numbers stay). Matching text on raw JSON could eat an escape, so JSON that parses
 * is never matched as text. A string that is JSON itself is read the same way, [MAX_DEPTH] levels down at most.
 *
 * - Free JSON (a tool's result, a trigger's settings, a transcript): each string through `SecretScrubber`, read beside
 *   its key as the raw JSON would be (`"client_secret":"…"`), so a credential's name still counts. The values of
 *   [STRUCTURAL] keys (`type`, ids, paths Locus finds a file by) are never touched.
 * - A call's arguments: [AuditRedactor]'s rules, a value under a key-like name or a form's password field becomes its
 *   label, and a whole connector (`connector_json`) is cleaned as a connector file ([ConnectorProposals]).
 *
 * When nothing changes the text is returned as it was, byte for byte.
 */
internal object BackupJson {
    const val MAX_DEPTH = 3
    const val CONNECTOR_JSON = "connector_json"

    private val STRUCTURAL = setOf(
        "type", "kind", "role", "id", "path", "workspacePath", "storedPath", "file", "treeUri", "mimeType", "mime_type",
        "media_type", "format", "status", "call_id", "callId", "tool_use_id", "toolCallId", "messageId", "conversationId",
        "sessionId", "acpSessionId",
    )

    /** Free text: cleaned as JSON when it is a JSON object or list, else scrubbed. */
    fun text(value: String, t: BackupText, depth: Int = 0): String {
        val parsed = parse(value, depth) ?: return t.scrub(value)
        return settle(value, parsed, free(parsed, t, depth), t)
    }

    /** A call's arguments: JSON cleaned with key names considered; text that isn't JSON as the Activity log shows it. */
    fun arguments(value: String, t: BackupText, depth: Int = 0): String {
        val parsed = parse(value, depth) ?: return t.redact(value)
        return settle(value, parsed, args(parsed, null, t, depth), t)
    }

    /** A JSON object or list in [value], unless it's [MAX_DEPTH] levels down already. */
    fun parse(value: String, depth: Int = 0): JsonElement? {
        val start = value.firstOrNull { !it.isWhitespace() }
        if (depth >= MAX_DEPTH || (start != '{' && start != '[')) return null
        return runCatching { Json.parseToJsonElement(value) }.getOrNull()?.takeIf { it is JsonObject || it is JsonArray }
    }

    /**
     * [raw] as it was when its cleaning changed nothing and the scrubber finds nothing in its text either; otherwise
     * as parsed and cleaned. A duplicate member's value, which a parser drops, never goes in unread.
     */
    private fun settle(raw: String, parsed: JsonElement, cleaned: JsonElement, t: BackupText): String =
        if (cleaned == parsed && t.scrub(raw) == raw) raw else cleaned.toString()

    /** Free JSON's strings scrubbed, the values of [STRUCTURAL] keys kept. */
    fun free(e: JsonElement, t: BackupText, depth: Int): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.mapValues { (k, v) -> if (k in STRUCTURAL) v else freeValue(k, v, t, depth) })
        is JsonArray -> JsonArray(e.map { free(it, t, depth) })
        is JsonPrimitive -> if (e.isString) JsonPrimitive(freeString(null, e.content, t, depth)) else e
    }

    private fun freeValue(key: String, v: JsonElement, t: BackupText, depth: Int): JsonElement =
        if (v is JsonPrimitive && v.isString) JsonPrimitive(freeString(key, v.content, t, depth)) else free(v, t, depth)

    private fun freeString(key: String?, s: String, t: BackupText, depth: Int): String {
        if (!t.mayHold(s) && (key == null || !t.mayHold(key))) return s
        if (parse(s, depth + 1) != null) return text(s, t, depth + 1)
        return if (key == null) t.scrub(s) else beside(key, s, t)
    }

    /**
     * [s] as the scrubber reads it in raw JSON, after its key (`"password":"…"`), so the name counts as it would in text.
     * When the key itself changes (it holds a vault value), the value is scrubbed alone.
     */
    private fun beside(key: String, s: String, t: BackupText): String {
        val head = "\"" + key + "\":\""
        val out = t.scrub(head + s + "\"")
        return if (out.startsWith(head) && out.endsWith("\"") && out.length > head.length) out.substring(head.length, out.length - 1) else t.scrub(s)
    }

    /** A call's arguments, as [AuditRedactor.arguments] reads them, with JSON in strings read as JSON. */
    private fun args(e: JsonElement, key: String?, t: BackupText, depth: Int): JsonElement = when (e) {
        is JsonObject -> {
            val form = AuditRedactor.formField(e)
            JsonObject(
                e.mapValues { (k, v) ->
                    when {
                        form && AuditRedactor.formValue(k, v) -> JsonPrimitive(AuditRedactor.label(AuditRedactor.FORM_FIELD))
                        k == CONNECTOR_JSON && v is JsonPrimitive && v.isString -> JsonPrimitive(ConnectorProposals.clean(v.content, t))
                        else -> args(v, k, t, depth)
                    }
                },
            )
        }
        is JsonArray -> JsonArray(e.map { args(it, key, t, depth) })
        is JsonPrimitive -> {
            val kind = key?.let(AuditRedactor::kindOfKey)
            when {
                kind != null && e.isString && e.content.isNotEmpty() -> JsonPrimitive(AuditRedactor.label(kind))
                e.isString -> JsonPrimitive(argString(e.content, t, depth))
                else -> e
            }
        }
    }

    private fun argString(s: String, t: BackupText, depth: Int): String =
        if (parse(s, depth + 1) != null) arguments(s, t, depth + 1) else t.redact(s)
}
