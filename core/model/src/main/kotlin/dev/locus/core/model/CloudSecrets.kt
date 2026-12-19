package dev.locus.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * How Bedrock and Vertex credentials sit in a provider's one encrypted secret ([AnthropicCloud]): AWS access keys as a
 * small JSON object (a plain string is a Bedrock API key), a Google service-account key file as it was pasted (other
 * text is an access token). core/llm reads them back when it signs or mints a token.
 */
object CloudSecrets {
    const val ACCESS_KEY_ID = "accessKeyId"
    const val SECRET_ACCESS_KEY = "secretAccessKey"
    const val SESSION_TOKEN = "sessionToken"

    /** Google's token endpoint, the only `token_uri` a service-account key may name (core/llm's GoogleServiceAccount mints there). */
    const val GOOGLE_TOKEN_URI = "https://oauth2.googleapis.com/token"

    private const val SERVICE_ACCOUNT = "service_account"

    /** What's wrong with a pasted Vertex credential, for the field's error. */
    enum class VertexKeyProblem { NOT_JSON, NOT_SERVICE_ACCOUNT, INCOMPLETE, FOREIGN_TOKEN_URI }

    /** AWS access keys as the secret to store; a blank [sessionToken] is left out (long-term keys). */
    fun awsKeys(accessKeyId: String, secretAccessKey: String, sessionToken: String = ""): String = buildJsonObject {
        put(ACCESS_KEY_ID, cleanCredential(accessKeyId))
        put(SECRET_ACCESS_KEY, cleanCredential(secretAccessKey))
        cleanCredential(sessionToken).takeIf { it.isNotEmpty() }?.let { put(SESSION_TOKEN, it) }
    }.toString()

    /**
     * [text] without any whitespace or control character, anywhere in it: a key or token that wrapped across lines
     * in a terminal or a document is one value again. Keys, secrets and tokens never contain spaces.
     */
    fun cleanCredential(text: String): String = text.filterNot { it.isWhitespace() || it.isISOControl() }

    /**
     * A typed Vertex credential as it is saved: a service-account key file (JSON) as it was pasted, since its
     * private key holds line breaks; an access token [cleanCredential]ed.
     */
    fun vertexCredential(text: String): String = if (text.trimStart().startsWith("{")) text else cleanCredential(text)

    /** Whether [secret] holds AWS access keys rather than a Bedrock API key. */
    fun isAwsKeys(secret: String): Boolean = jsonObject(secret)?.let { it.containsKey(ACCESS_KEY_ID) } == true

    /**
     * Why a pasted Vertex credential can't be used, or null: anything that doesn't start with `{` is an access token;
     * JSON must be a service-account key with `client_email` and `private_key`, and a `token_uri`, when it has one,
     * must be Google's ([GOOGLE_TOKEN_URI]).
     */
    fun vertexKeyProblem(text: String): VertexKeyProblem? {
        val o = jsonObject(text)
        val tokenUri = o?.string("token_uri")
        return when {
            !text.trimStart().startsWith("{") -> null
            o == null -> VertexKeyProblem.NOT_JSON
            o.string("type") != SERVICE_ACCOUNT -> VertexKeyProblem.NOT_SERVICE_ACCOUNT
            o.string("client_email").isNullOrBlank() || o.string("private_key").isNullOrBlank() -> VertexKeyProblem.INCOMPLETE
            tokenUri != null && tokenUri != GOOGLE_TOKEN_URI -> VertexKeyProblem.FOREIGN_TOKEN_URI
            else -> null
        }
    }

    /** The `project_id` in a pasted service-account key, to fill a blank project field. */
    fun serviceAccountProject(text: String): String? = jsonObject(text)?.takeIf { vertexKeyProblem(text) == null }?.string("project_id")

    /**
     * The parts of a stored cloud credential that are secret, for scrubbing text of them; null when [value] isn't one
     * of the two cloud shapes (any other secret is secret whole).
     *
     * - AWS access keys ([awsKeys]): the access key ID, the secret access key and the session token.
     * - A Google service-account key file: only `private_key` (as stored, its base64 body without the BEGIN/END
     *   lines, and each line of that body) and `private_key_id`. Its other fields are public: `"service_account"`,
     *   `googleapis.com` addresses, the project ID, the client email and ID. Treating them as secrets would hide every
     *   mention of the project and refuse any page that loads Google Fonts.
     */
    fun secretParts(value: String): List<String>? {
        val o = jsonObject(value) ?: return null
        return when {
            o.containsKey(ACCESS_KEY_ID) -> listOf(ACCESS_KEY_ID, SECRET_ACCESS_KEY, SESSION_TOKEN).mapNotNull { o.string(it)?.takeIf(String::isNotBlank) }
            o.string("type") == SERVICE_ACCOUNT -> privateKeyParts(o.string("private_key")) + listOfNotNull(o.string("private_key_id")?.takeIf(String::isNotBlank))
            else -> null
        }
    }

    private fun privateKeyParts(pem: String?): List<String> {
        if (pem.isNullOrBlank()) return emptyList()
        val lines = pem.lines().map(String::trim).filter { it.isNotEmpty() && !it.startsWith("-----") }
        return listOf(pem.trim(), lines.joinToString("")) + lines
    }

    private fun jsonObject(text: String): JsonObject? =
        if (!text.trimStart().startsWith("{")) null else runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
}
