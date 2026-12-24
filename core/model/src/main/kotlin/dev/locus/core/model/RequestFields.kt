package dev.locus.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What is wrong with the fields someone wants to add ([RequestFields.check]). */
sealed interface FieldProblem {
    /** Not JSON (or not strictly: an unquoted word, a trailing comma). */
    data object NotJson : FieldProblem

    /** JSON, but not an object of named fields. */
    data object NotObject : FieldProblem

    /** More than [RequestFields.MAX_LENGTH] characters. */
    data object TooLong : FieldProblem

    /** More than [RequestFields.MAX_FIELDS] fields. */
    data object TooMany : FieldProblem

    /** Nested deeper than [RequestFields.MAX_DEPTH]. */
    data object TooDeep : FieldProblem

    /** [name] is there twice, or in two spellings a server may read as one. Null: twice inside a value. */
    data class Duplicate(val name: String?) : FieldProblem

    /** The field at [path] is Locus's own ([owner]). */
    data class Owned(val path: String, val owner: FieldOwner) : FieldProblem

    /** Locus writes keys of its own into [name], so it has to be an object. */
    data class NeedsObject(val name: String) : FieldProblem
}

/**
 * JSON fields people add to a provider's requests (Settings → Models → a provider, #898): read ([parse]), checked
 * against the fields Locus owns ([check], [RequestFieldRules]) and merged into the finished request ([merge]).
 * docs/design/request-fields.md.
 *
 * The names are in the settings ([ProviderNetwork.fieldNames]) and the values in the vault, as an extra header's.
 */
object RequestFields {
    const val MAX_FIELDS = 16
    const val MAX_LENGTH = 8_192
    const val MAX_DEPTH = 16

    /** What was read from the text: the [fields], or the [problem] with it. */
    data class Parsed(val fields: JsonObject?, val problem: FieldProblem?) {
        /** Names only: a value may be secret. */
        override fun toString() = "Parsed(fields=${fields?.keys}, problem=$problem)"
    }

    /** [text] as an object of fields for [format], with the first problem found. */
    fun parse(text: String, format: ApiFormat): Parsed {
        val root = if (text.length > MAX_LENGTH) null else strict(text)
        val problem = when {
            text.length > MAX_LENGTH -> FieldProblem.TooLong
            root == null -> FieldProblem.NotJson
            root !is JsonObject -> FieldProblem.NotObject
            else -> check(root, format) ?: FieldProblem.Duplicate(null).takeIf { colons(text) > entries(root) }
        }
        return Parsed((root as? JsonObject)?.takeIf { problem == null }, problem)
    }

    /** One saved value back as JSON, or null when it isn't. */
    fun value(text: String): JsonElement? = strict(text)

    /** The first problem with adding [fields] to requests of [format], or null. */
    fun check(fields: JsonObject, format: ApiFormat): FieldProblem? {
        val seen = mutableSetOf<String>()
        return when {
            fields.size > MAX_FIELDS -> FieldProblem.TooMany
            depth(fields) > MAX_DEPTH -> FieldProblem.TooDeep
            else -> fields.entries.firstNotNullOfOrNull { (name, value) ->
                if (seen.add(RequestFieldRules.normalize(name))) checkOne(name, value, format) else FieldProblem.Duplicate(name)
            }
        }
    }

    private fun checkOne(name: String, value: JsonElement, format: ApiFormat): FieldProblem? {
        val owner = RequestFieldRules.owner(format, name)
        return when {
            owner != null -> FieldProblem.Owned(name, owner)
            !RequestFieldRules.shared(format, name) -> null
            value !is JsonObject -> FieldProblem.NeedsObject(name)
            else -> {
                val seen = mutableSetOf<String>()
                value.keys.firstNotNullOfOrNull { key ->
                    val path = "$name.$key"
                    RequestFieldRules.owner(format, path)?.let { FieldProblem.Owned(path, it) }
                        ?: FieldProblem.Duplicate(path).takeUnless { seen.add(RequestFieldRules.normalize(key)) }
                }
            }
        }
    }

    /**
     * [body] with [fields] after it, objects joined key by key. Nothing in [body] is ever replaced: [check] refuses a
     * field Locus writes before it gets here, and one that would still collide throws [IllegalStateException] naming it.
     */
    fun merge(body: JsonObject, fields: JsonObject, path: String = ""): JsonObject {
        if (fields.isEmpty()) return body
        val out = LinkedHashMap<String, JsonElement>(body)
        for ((name, value) in fields) {
            val same = body.keys.firstOrNull { RequestFieldRules.normalize(it) == RequestFieldRules.normalize(name) }
            val own = same?.let { body.getValue(it) }
            out[same ?: name] = when {
                own == null -> value
                own is JsonObject && value is JsonObject -> merge(own, value, "$path$name.")
                else -> error("The added field $path$name is one Locus sends itself.")
            }
        }
        return JsonObject(out)
    }

    /** [text] as strict JSON: kotlinx's parser also takes unquoted words (`{"a": yes}`), which no server would. */
    private fun strict(text: String): JsonElement? = runCatching { Json.parseToJsonElement(text) }.getOrNull()?.takeIf(::wellFormed)

    private fun wellFormed(e: JsonElement): Boolean = when (e) {
        is JsonObject -> e.values.all(::wellFormed)
        is JsonArray -> e.all(::wellFormed)
        is JsonNull -> true
        is JsonPrimitive -> e.isString || e.content == "true" || e.content == "false" || NUMBER.matches(e.content)
    }

    /** The colons outside strings, one per key as written; the parser keeps only the last of a key given twice. */
    private fun colons(text: String): Int = STRING.replace(text, "").count { it == ':' }

    private fun entries(e: JsonElement): Int = when (e) {
        is JsonObject -> e.size + e.values.sumOf(::entries)
        is JsonArray -> e.sumOf(::entries)
        else -> 0
    }

    private fun depth(e: JsonElement): Int = when (e) {
        is JsonObject -> 1 + (e.values.maxOfOrNull(::depth) ?: 0)
        is JsonArray -> 1 + (e.maxOfOrNull(::depth) ?: 0)
        else -> 0
    }

    private val NUMBER = Regex("""-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?""")

    /** Possessive, so a long string can't overflow the regex engine's stack. */
    private val STRING = Regex(""""(?:[^"\\]++|\\.)*+"""")
}
