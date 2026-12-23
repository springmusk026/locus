package dev.locus.core.agent

import dev.locus.core.model.AuditEntry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The Activity log as the user sees it: an [AuditEntry]'s arguments and result preview with secrets
 * taken out, each replaced by a label saying what kind of value was there (`[redacted: password]`).
 * The log keeps the call as it was made, and what the model gets is never touched; this is display
 * only. See docs/design/taint.md, "What the Activity log shows".
 *
 * It reuses [SecretScrubber] (the vault's values and credential patterns, as the "What was sent" viewer
 * does) and adds what an argument list has that a request body doesn't:
 * - a value under a secret-shaped key (`Authorization`, `password`, `api_key`, `token`, `cookie`…);
 * - a form field whose name or label says it's a password, card or one-time code;
 * - the password in a `scheme://user:password@host` URL;
 * - secret-looking query parameters (`?token=…`, `&sig=…`, `&code=…`).
 */
class AuditRedactor(vaultValues: Collection<String> = emptyList()) {
    private val scrubber = SecretScrubber(vaultValues, vaultLabel = label(VAULT))

    /** [entry] as the Activity screen shows it. */
    fun entry(entry: AuditEntry): AuditEntry =
        entry.copy(argumentsJson = arguments(entry.argumentsJson), resultPreview = text(entry.resultPreview))

    /** A call's arguments: JSON with secret values replaced; text that isn't JSON goes through [text]. */
    fun arguments(json: String): String {
        val parsed = runCatching { Json.parseToJsonElement(json) }.getOrNull() ?: return text(json)
        return redact(parsed, key = null).toString()
    }

    /** Free text (a result preview, an argument that isn't JSON). */
    fun text(value: String): String {
        return withAddressSecrets(value, null, scrubber::scrub).replace(SecretScrubber.SECRET, label(CREDENTIAL))
    }

    private fun redact(element: JsonElement, key: String?): JsonElement = when (element) {
        is JsonObject -> redactObject(element)
        is JsonArray -> JsonArray(element.map { redact(it, key) })
        is JsonPrimitive -> {
            val kind = key?.let(::kindOfKey)
            when {
                // Only strings: `max_tokens: 4000` or `password_required: true` hold no secret.
                kind != null && element.isString && element.content.isNotEmpty() -> JsonPrimitive(label(kind))
                element.isString -> JsonPrimitive(text(element.content))
                else -> element
            }
        }
    }

    private fun redactObject(obj: JsonObject): JsonObject {
        val sensitiveField = formField(obj)
        return JsonObject(
            obj.mapValues { (k, v) ->
                if (sensitiveField && formValue(k, v)) {
                    JsonPrimitive(label(FORM_FIELD))
                } else {
                    redact(v, k)
                }
            },
        )
    }

    companion object {
        const val VAULT = "saved secret"
        const val AUTHORIZATION = "Authorization header"
        const val COOKIE = "cookie"
        const val PASSWORD = "password"
        const val TOKEN = "token or key"
        const val FORM_FIELD = "password field"
        const val URL_CREDENTIAL = "password in URL"
        const val QUERY = "secret query value"
        const val CREDENTIAL = "credential"

        fun label(kind: String) = "[redacted: $kind]"

        /**
         * [value] through [scrub] with secret query values and the password in an address taken out first and last, as
         * the Activity log shows free text ([text]): each becomes [replacement], or the label of its kind when null. Query
         * values go first, so `&token=…` says it was a query value rather than a credential by its name. Each pattern
         * runs only on text with the signs every match of it has (#906): `?` or `&` and `=`; `://` and `@`.
         */
        fun withAddressSecrets(value: String, replacement: String?, scrub: (String) -> String): String {
            val query = '=' in value && ('?' in value || '&' in value)
            val out = scrub(if (query) QUERY_SECRET.replace(value) { m -> m.groupValues[1] + (replacement ?: label(QUERY)) } else value)
            if ("://" !in out || '@' !in out) return out
            return URL_PASSWORD.replace(out) { m -> m.groupValues[1] + ":" + (replacement ?: label(URL_CREDENTIAL)) + "@" }
        }

        /** The kind of secret a value under [key] is, or null for an ordinary key. */
        fun kindOfKey(key: String): String? {
            val k = key.lowercase().replace('-', '_')
            return when {
                "authorization" in k -> AUTHORIZATION
                "cookie" in k -> COOKIE
                PASSWORD_KEY.containsMatchIn(k) -> PASSWORD
                TOKEN_KEY.containsMatchIn(k) -> TOKEN
                else -> null
            }
        }

        /** A form field described by its name or label: {"name": "password", "value": "…"}. */
        fun formField(obj: JsonObject): Boolean = obj.entries.any { (k, v) ->
            k.lowercase() in FIELD_NAME_KEYS && (v as? JsonPrimitive)?.contentOrNull?.let { SENSITIVE_FIELD.containsMatchIn(it) } == true
        }

        /** In a [formField]'s object: whether [value], under [key], is the field's value, which goes. */
        fun formValue(key: String, value: JsonElement): Boolean =
            key.lowercase() in FIELD_VALUE_KEYS && value is JsonPrimitive && value.contentOrNull?.isNotEmpty() == true

        private val PASSWORD_KEY = Regex("""passw|passwd|passphrase|^pass$|^pin$|^otp$|^cvv$|^cvc$|card_?number""")
        private val TOKEN_KEY = Regex("""token|secret|api_?key|apikey|private_?key|credential|signature|^sig$|^x_api_key$|session_?id""")

        private val FIELD_NAME_KEYS = setOf("name", "label", "field", "id", "type", "autocomplete", "placeholder")
        private val FIELD_VALUE_KEYS = setOf("value", "text")
        private val SENSITIVE_FIELD = Regex("""(?i)passw|passcode|\bpin\b|one[- ]time|\botp\b|cvv|cvc|card ?number|security code""")

        // Starts only where a scheme does and reads each part once, so crafted text costs one pass (#685).
        internal val URL_PASSWORD = Regex("""((?<![a-zA-Z0-9+.\-])[a-zA-Z][a-zA-Z0-9+.\-]{0,31}+://[^/\s:@"]{0,256}+):(?!\[)([^@\s/"]{1,256}+)@""")
        internal val QUERY_SECRET = Regex(
            """(?i)([?&](?:access_token|refresh_token|id_token|token|api_key|apikey|key|secret|client_secret|sig|signature|password|pass|auth|code|session|sid|x-amz-signature|x-amz-credential)=)(?!\[)[^&#\s"]+""",
        )
    }
}
