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

    /** What's wrong with a pasted Vertex credential, for the field's error. */
    enum class VertexKeyProblem { NOT_JSON, NOT_SERVICE_ACCOUNT, INCOMPLETE }

    /** AWS access keys as the secret to store; a blank [sessionToken] is left out (long-term keys). */
    fun awsKeys(accessKeyId: String, secretAccessKey: String, sessionToken: String = ""): String = buildJsonObject {
        put(ACCESS_KEY_ID, accessKeyId.trim())
        put(SECRET_ACCESS_KEY, secretAccessKey.trim())
        if (sessionToken.isNotBlank()) put(SESSION_TOKEN, sessionToken.trim())
    }.toString()

    /** Whether [secret] holds AWS access keys rather than a Bedrock API key. */
    fun isAwsKeys(secret: String): Boolean = jsonObject(secret)?.let { it.containsKey(ACCESS_KEY_ID) } == true

    /**
     * Why a pasted Vertex credential can't be used, or null: anything that doesn't start with `{` is an access token;
     * JSON must be a service-account key with `client_email` and `private_key`.
     */
    fun vertexKeyProblem(text: String): VertexKeyProblem? {
        val o = jsonObject(text)
        return when {
            !text.trimStart().startsWith("{") -> null
            o == null -> VertexKeyProblem.NOT_JSON
            o.string("type") != "service_account" -> VertexKeyProblem.NOT_SERVICE_ACCOUNT
            o.string("client_email").isNullOrBlank() || o.string("private_key").isNullOrBlank() -> VertexKeyProblem.INCOMPLETE
            else -> null
        }
    }

    /** The `project_id` in a pasted service-account key, to fill a blank project field. */
    fun serviceAccountProject(text: String): String? = jsonObject(text)?.takeIf { vertexKeyProblem(text) == null }?.string("project_id")

    private fun jsonObject(text: String): JsonObject? =
        if (!text.trimStart().startsWith("{")) null else runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
}
