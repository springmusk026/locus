package dev.locus.core.model

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The values of added request fields ([RequestFields]): what Locus fills in, what counts as secret, what a viewer shows. */
object RequestFieldValues {
    /** Filled in with an id made up for the chat: the same for all its requests, and not Locus's own id for it. */
    const val CHAT_ID = "{chat_id}"

    /** Filled in with Locus's version. */
    const val APP_VERSION = "{app_version}"

    /** [CHAT_ID] in a request that belongs to no chat. */
    const val NO_CHAT = "none"

    /** What "What was sent" shows in place of an added field's value. */
    const val HIDDEN = "[hidden]"

    private const val MIN_SECRET = 6
    private const val MAX_WORD = 12

    /** Whether [text], one saved value, needs a chat's id. */
    fun usesChatId(text: String): Boolean = CHAT_ID in text

    /** [value] with [CHAT_ID] and [APP_VERSION] filled in, in its strings (never its names). */
    fun filled(value: JsonElement, chatId: String?, appVersion: String): JsonElement = strings(value) {
        it.replace(CHAT_ID, chatId ?: NO_CHAT).replace(APP_VERSION, appVersion)
    }

    /**
     * The parts of [value] (a saved field's JSON) to keep out of logs, errors and tool output: its strings and long
     * numbers. Not a short plain word ("priority", "anthropic"), nor anything under [MIN_SECRET] characters: replacing
     * those everywhere would garble ordinary text and protect nothing. A value that isn't JSON counts whole.
     */
    fun secretParts(value: String): List<String> = RequestFields.value(value)?.let(::leaves)?.filter(::secretLike)?.distinct() ?: listOf(value)

    private fun secretLike(s: String): Boolean =
        s.length >= MIN_SECRET && !(s.length <= MAX_WORD && s.all { it in 'a'..'z' }) && s != CHAT_ID && s != APP_VERSION

    private fun leaves(e: JsonElement): List<String> = when (e) {
        is JsonObject -> e.values.flatMap(::leaves)
        is JsonArray -> e.flatMap(::leaves)
        is JsonPrimitive -> listOf(e.content)
    }

    /**
     * [body] as a viewer may show it: each of [fields] by name, its value [HIDDEN]. Inside an object Locus writes too
     * only the added keys are hidden.
     */
    fun hidden(body: JsonObject, fields: JsonObject, format: ApiFormat): JsonObject = JsonObject(
        body.mapValues { (name, value) ->
            val added = fields.entries.firstOrNull { RequestFieldRules.normalize(it.key) == RequestFieldRules.normalize(name) }?.value
            when {
                added == null -> value
                RequestFieldRules.shared(format, name) && value is JsonObject && added is JsonObject -> {
                    val keys = added.keys.map(RequestFieldRules::normalize)
                    JsonObject(value.mapValues { (k, v) -> if (RequestFieldRules.normalize(k) in keys) JsonPrimitive(HIDDEN) else v })
                }
                else -> JsonPrimitive(HIDDEN)
            }
        },
    )

    private fun strings(e: JsonElement, change: (String) -> String): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.mapValues { strings(it.value, change) })
        is JsonArray -> JsonArray(e.map { strings(it, change) })
        is JsonPrimitive -> if (e.isString) JsonPrimitive(change(e.content)) else e
    }
}
