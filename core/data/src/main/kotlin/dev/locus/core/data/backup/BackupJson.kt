package dev.locus.core.data.backup

import dev.locus.core.agent.AuditRedactor
import dev.locus.core.model.KeyNames
import dev.locus.core.model.NameKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * JSON as a backup without keys copies it (#847): parsed, its values cleaned, and written back of the same shape (a
 * string stays a string). Matching text on raw JSON could eat an escape, so JSON that parses is never matched as text.
 * A string that is JSON itself is read the same way, [MAX_DEPTH] levels down at most.
 *
 * - Locus's own JSON ([own]: a trigger's settings and state, a proposal's preview, an agent chat's transcript, agent-home's
 *   lists): the values of [STRUCTURAL] keys (`type`, ids, paths Locus finds a file by) and the keys themselves are kept,
 *   since Locus wrote them and reads them back. Every other string is cleaned.
 * - Any other JSON (a tool's result, JSON inside a string): every value is cleaned, and every key too, kept unique.
 * - A call's arguments: [AuditRedactor]'s rules, a value under a key-like name or a form's password field becomes its
 *   label (a number too), and a whole connector (`connector_json`) is cleaned as a connector file ([ConnectorProposals]).
 *
 * Anywhere, a number the scrubber would take out (a vault value of digits) becomes the label string; booleans and null
 * stay. When nothing changes the text is returned as it was, byte for byte.
 */
internal object BackupJson {
    const val MAX_DEPTH = 3
    const val CONNECTOR_JSON = "connector_json"

    private val STRUCTURAL = setOf(
        "type", "kind", "role", "id", "key", "path", "workspacePath", "storedPath", "file", "treeUri", "mimeType", "mime_type",
        "media_type", "format", "status", "call_id", "callId", "tool_use_id", "toolCallId", "messageId", "conversationId",
        "sessionId", "acpSessionId", "slug", "after",
    )

    /** Free text: cleaned as JSON when it is a JSON object or list, else scrubbed. [own]: Locus's own JSON. */
    fun text(value: String, t: BackupText, depth: Int = 0, own: Boolean = false): String {
        val parsed = parse(value, depth) ?: return t.scrub(value)
        return settle(value, parsed, free(parsed, t, depth, own))
    }

    /** A call's arguments: JSON cleaned with key names considered; text that isn't JSON as the Activity log shows it. */
    fun arguments(value: String, t: BackupText, depth: Int = 0): String {
        val parsed = parse(value, depth) ?: return JsonValues.deepArguments(value, t.redact(value))
        return settle(value, parsed, args(parsed, null, t, depth))
    }

    /** What arguments too deep to clean as JSON become when they held a key. */
    val REMOVED_ARGUMENTS = JsonObject(mapOf("removed" to JsonPrimitive(AuditRedactor.label(AuditRedactor.CREDENTIAL)))).toString()

    /**
     * A JSON object or list in [value], unless it's [MAX_DEPTH] levels down already or nests deeper than
     * [JsonScan.MAX_DEPTH] (then it is read as text: walking it could overflow the stack).
     */
    fun parse(value: String, depth: Int = 0): JsonElement? {
        if (depth >= MAX_DEPTH || !JsonScan.looksLikeJson(value) || JsonScan.tooDeep(value)) return null
        return runCatching { Json.parseToJsonElement(value) }.getOrNull()?.takeIf { it is JsonObject || it is JsonArray }
    }

    /**
     * [raw] as it was when its cleaning changed nothing and no object repeats a member; otherwise as parsed and cleaned.
     * A repeated member's value, which a parser drops, never goes in unread.
     */
    private fun settle(raw: String, parsed: JsonElement, cleaned: JsonElement): String =
        if (cleaned == parsed && !JsonScan.duplicates(raw)) raw else cleaned.toString()

    /** Free JSON's strings scrubbed; in [own] JSON, the keys and the values of [STRUCTURAL] keys kept. */
    fun free(e: JsonElement, t: BackupText, depth: Int, own: Boolean = false): JsonElement = when (e) {
        is JsonObject -> if (own) {
            JsonObject(e.mapValues { (k, v) -> if (k in STRUCTURAL) v else freeValue(k, v, t, depth, own) })
        } else {
            JsonValues.keys(e, t) { k, v -> freeValue(k, v, t, depth, own) }
        }
        is JsonArray -> JsonArray(e.map { free(it, t, depth, own) })
        // In Locus's own JSON a number is never touched (a time or a count that happens to hold a PIN's digits).
        is JsonPrimitive -> when {
            e.isString -> JsonPrimitive(freeString(null, e.content, t, depth))
            own -> e
            else -> JsonValues.number(e, t)
        }
    }

    private fun freeValue(key: String, v: JsonElement, t: BackupText, depth: Int, own: Boolean): JsonElement =
        if (v is JsonPrimitive && v.isString) JsonPrimitive(freeString(key, v.content, t, depth)) else free(v, t, depth, own)

    private fun freeString(key: String?, s: String, t: BackupText, depth: Int): String {
        val may = t.mayHold(s) || (key != null && t.mayHold(key))
        return when {
            !may -> s
            // JSON inside a string is never Locus's own: every value in it is cleaned.
            parse(s, depth + 1) != null -> text(s, t, depth + 1)
            key == null -> t.scrub(s)
            else -> JsonValues.beside(key, s, t)
        }
    }

    /** A call's arguments, as [AuditRedactor.arguments] reads them, with JSON in strings read as JSON and keys cleaned. */
    private fun args(e: JsonElement, key: String?, t: BackupText, depth: Int): JsonElement = when (e) {
        is JsonObject -> {
            val form = AuditRedactor.formField(e)
            JsonValues.keys(e, t) { k, v ->
                when {
                    form && AuditRedactor.formValue(k, v) -> JsonPrimitive(AuditRedactor.label(AuditRedactor.FORM_FIELD))
                    k == CONNECTOR_JSON && v is JsonPrimitive && v.isString -> JsonPrimitive(ConnectorProposals.clean(v.content, t))
                    else -> args(v, k, t, depth)
                }
            }
        }
        is JsonArray -> JsonArray(e.map { args(it, key, t, depth) })
        is JsonPrimitive -> argPrimitive(e, key, t, depth)
    }

    private fun argPrimitive(e: JsonPrimitive, key: String?, t: BackupText, depth: Int): JsonElement {
        val kind = key?.let(AuditRedactor::kindOfKey)
        // A number under a credential's name (`"pin": 1234`), not a count of tokens (`max_tokens`, KeyNames).
        val credentialNumber = kind != null && !e.isString && e !is JsonNull && e.content !in JsonValues.BOOLEANS && KeyNames.of(key) != NameKind.PLAIN
        return when {
            (kind != null && e.isString && e.content.isNotEmpty()) || credentialNumber -> JsonPrimitive(AuditRedactor.label(kind ?: AuditRedactor.CREDENTIAL))
            e.isString -> JsonPrimitive(argString(e.content, t, depth))
            else -> JsonValues.number(e, t)
        }
    }

    private fun argString(s: String, t: BackupText, depth: Int): String =
        if (parse(s, depth + 1) != null) arguments(s, t, depth + 1) else t.redact(s)
}
