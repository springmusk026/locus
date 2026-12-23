package dev.locus.core.data.backup

import dev.locus.core.agent.SecretScrubber
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Single values of JSON a backup without keys cleans ([BackupJson], #847): numbers, keys, and a string read beside its key. */
internal object JsonValues {
    val BOOLEANS = setOf("true", "false")

    /**
     * Arguments too deep to walk ([JsonScan.MAX_DEPTH]) whose text lost something: a small valid object with the label
     * instead ([BackupJson.REMOVED_ARGUMENTS]), since arguments must stay JSON. Anything else as [redacted] made it.
     */
    fun deepArguments(value: String, redacted: String): String =
        if (redacted != value && JsonScan.looksLikeJson(value) && JsonScan.tooDeep(value)) BackupJson.REMOVED_ARGUMENTS else redacted

    /** Whether [p] is a number (not a boolean or null) that is, whole, a vault value. A part of a number never counts. */
    fun vaultNumber(p: JsonPrimitive, t: BackupText): Boolean = !p.isString && p !is JsonNull && p.content !in BOOLEANS && t.isVaultValue(p.content)

    /** A number that is a vault value, as the label string; any other number, booleans and null as they are. */
    fun number(p: JsonPrimitive, t: BackupText): JsonElement = if (vaultNumber(p, t)) JsonPrimitive(SecretScrubber.SECRET) else p

    /**
     * [o] with each key cleaned (a key can hold a vault value or a token) and each value through [value], read under the
     * key as it was. Two keys that clean to the same text get ` 2`, ` 3` after the later ones, so none is lost.
     */
    fun keys(o: JsonObject, t: BackupText, value: (String, JsonElement) -> JsonElement): JsonObject {
        val out = LinkedHashMap<String, JsonElement>()
        o.forEach { (k, v) ->
            val clean = t.scrub(k)
            var unique = clean
            var n = 2
            while (unique in out) unique = "$clean ${n++}"
            out[unique] = value(k, v)
        }
        return JsonObject(out)
    }

    /**
     * [s] as the scrubber reads it in raw JSON, after its key (`"password":"…"`), so the name counts as it would in text.
     * When the key itself changes (it holds a vault value), the value is scrubbed alone.
     */
    fun beside(key: String, s: String, t: BackupText): String {
        val head = "\"" + key + "\":\""
        val out = t.scrub(head + s + "\"")
        return if (out.startsWith(head) && out.endsWith("\"") && out.length > head.length) out.substring(head.length, out.length - 1) else t.scrub(s)
    }
}
