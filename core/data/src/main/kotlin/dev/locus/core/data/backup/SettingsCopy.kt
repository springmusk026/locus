package dev.locus.core.data.backup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * `settings.json` in a backup without keys (#847), decided field by field. Text a person wrote is cleaned (the custom
 * instructions, the helper prompts, names and labels, reminders, a rule's message and pattern, a remembered approval's
 * value); a provider's address loses a password in it and secret query values, as the Activity screen shows them, but
 * keeps ids in its path (an account id in a gateway's address is no key); a command Locus
 * runs (a custom agent's, a rule's) is cleaned as a connector's command line ([CommandLineSecrets]). Everything else
 * (ids, switches, permissions, seals, host names, certificates) stays. Written as parsed, so it still loads, and a
 * restore seals it with the phone's key as before (`resealSettingsFile`).
 */
internal object SettingsCopy {
    private enum class Kind { TEXT, ADDRESS, COMMAND, VALUES }

    private val TOP = mapOf(
        "customInstructions" to Kind.TEXT, "titlePrompt" to Kind.TEXT, "suggestionsPrompt" to Kind.TEXT, "compactionPrompt" to Kind.TEXT,
    )

    /** For a list of objects (or a map of such lists, by id) at the top: the fields of each object and what they are. */
    private val LISTS = mapOf(
        "providers" to mapOf("name" to Kind.TEXT, "baseUrl" to Kind.ADDRESS),
        "providerDrafts" to mapOf("name" to Kind.TEXT, "baseUrl" to Kind.ADDRESS, "headers" to Kind.VALUES, "fields" to Kind.VALUES, "chatTitle" to Kind.TEXT),
        "customAgents" to mapOf("name" to Kind.TEXT, "command" to Kind.COMMAND),
        "projectRules" to mapOf("name" to Kind.TEXT, "pattern" to Kind.TEXT, "command" to Kind.COMMAND, "message" to Kind.TEXT),
        "rememberedApprovals" to mapOf("value" to Kind.TEXT),
        "reminders" to mapOf("text" to Kind.TEXT),
        "connectedFolders" to mapOf("name" to Kind.TEXT),
    )

    fun clean(item: BackupArchive.Item, cleaning: BackupCleaning): BackupArchive.Item = cleaning.copy(item) { text ->
        val parsed = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
        if (parsed == null) {
            cleaning.text.text(text)
        } else {
            val cleaned = JsonObject(parsed.mapValues { (k, v) -> top(k, v, cleaning.text) })
            if (cleaned == parsed) text else cleaned.toString()
        }
    }

    private fun top(key: String, value: JsonElement, t: BackupText): JsonElement {
        val fields = LISTS[key]
        return when {
            TOP[key] != null -> field(TOP.getValue(key), value, t)
            fields == null -> value
            value is JsonArray -> objects(value, fields, t)
            // projectRules: by project id, a list each.
            value is JsonObject -> JsonObject(value.mapValues { (_, list) -> (list as? JsonArray)?.let { objects(it, fields, t) } ?: list })
            else -> value
        }
    }

    private fun objects(list: JsonArray, fields: Map<String, Kind>, t: BackupText) = JsonArray(
        list.map { o -> (o as? JsonObject)?.let { JsonObject(it.mapValues { (k, v) -> fields[k]?.let { kind -> field(kind, v, t) } ?: v }) } ?: o },
    )

    private fun field(kind: Kind, value: JsonElement, t: BackupText): JsonElement {
        val s = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
        val cleaned = when {
            // A draft's headers and request fields, by name: read as a call's arguments, so a credential's header loses its value.
            kind == Kind.VALUES -> (value as? JsonObject)?.let { Json.parseToJsonElement(t.arguments(it.toString())) }
            s == null -> null
            else -> JsonPrimitive(
                when (kind) {
                    Kind.ADDRESS -> t.scrub(s)
                    Kind.COMMAND -> t.scrub(CommandLineSecrets.local(s, emptyList()).first ?: s)
                    else -> t.text(s)
                },
            )
        }
        return if (cleaned == null || cleaned == value) value else cleaned
    }

    /**
     * The string fields of the classes [LISTS] reads that are kept as they are, by list and dotted path: ids, model and
     * header names, hosts. With [LISTS], every string field of each is decided (`NoKeysReviewTest` checks).
     */
    val KEPT: Map<String, Set<String>> = mapOf(
        "providers" to setOf("id", "model", "effort", "network.headerNames", "network.fieldNames", "network.proxy.host", "network.certificateIds"),
        "providerDrafts" to setOf("id", "models", "conversationId", "taintSources"),
        "customAgents" to setOf("id"),
    )

    /** The fields cleaned in each list's objects. */
    val CLEANED: Map<String, Set<String>> get() = LISTS.mapValues { it.value.keys }
}
