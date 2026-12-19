package dev.locus.core.llm

import dev.locus.core.model.AnthropicCloud
import dev.locus.core.model.CloudSecrets
import io.ktor.client.HttpClient
import kotlinx.serialization.json.JsonObject
import java.time.Instant

/**
 * The request address and credential headers for Claude on a cloud platform ([AnthropicCloud]). The secret is the one
 * stored for the provider (encrypted, never sent to the model):
 *
 * - Bedrock: a Bedrock API key goes as `Authorization: Bearer` (the docs: "pass the token in the x-api-key header or as
 *   Authorization: Bearer"); AWS access keys, stored as [CloudSecrets.awsKeys],
 *   sign the request with SigV4 for `bedrock-mantle` in the provider's region.
 * - Vertex: a service-account key file mints OAuth tokens ([GoogleServiceAccount]); any other text is an access token
 *   used as it is (`gcloud auth print-access-token`, good for about an hour).
 */
internal object AnthropicCloudAuth {
    /** Where the Messages request for [model] goes on [cloud]. */
    fun url(cloud: AnthropicCloud, model: String): String = when (cloud) {
        is AnthropicCloud.Bedrock -> "${cloud.baseUrl}/v1/messages"
        is AnthropicCloud.Vertex -> "${cloud.baseUrl}/$model:streamRawPredict"
    }

    /** The headers that carry [secret] for a POST of [body] to [cloud], at [now] (SigV4's clock). */
    suspend fun headers(http: HttpClient, cloud: AnthropicCloud, secret: String, body: ByteArray, now: Instant = Instant.now()): Map<String, String> =
        when (cloud) {
            is AnthropicCloud.Bedrock -> {
                val keys = awsKeys(secret)
                if (keys == null) {
                    mapOf("Authorization" to "Bearer ${secret.trim()}")
                } else {
                    val path = "/anthropic/v1/messages"
                    SigV4.sign("POST", path, mapOf("host" to cloud.host), body, keys, cloud.region, AnthropicCloud.BEDROCK_SERVICE, now)
                }
            }
            is AnthropicCloud.Vertex -> {
                val token = if (GoogleServiceAccount.looksLikeJson(secret)) {
                    GoogleServiceAccount.accessToken(http, GoogleServiceAccount.parse(secret))
                } else {
                    secret.trim()
                }
                mapOf("Authorization" to "Bearer $token")
            }
        }

    /** AWS access keys stored as JSON, or null when [secret] is a Bedrock API key. A JSON object without both keys is an error. */
    fun awsKeys(secret: String): AwsCredentials? {
        if (!secret.trimStart().startsWith("{")) return null
        val o = runCatching { LlmJson.parseToJsonElement(secret) as JsonObject }.getOrNull()
        val id = o?.string(ACCESS_KEY_ID)?.trim().orEmpty()
        val key = o?.string(SECRET_ACCESS_KEY)?.trim().orEmpty()
        if (id.isEmpty() || key.isEmpty()) throw LlmException("The saved AWS access keys are incomplete. Enter the access key ID and secret access key again in Settings → Models.")
        return AwsCredentials(id, key, o?.string(SESSION_TOKEN)?.trim()?.takeIf { it.isNotEmpty() })
    }

    private const val ACCESS_KEY_ID = CloudSecrets.ACCESS_KEY_ID
    private const val SECRET_ACCESS_KEY = CloudSecrets.SECRET_ACCESS_KEY
    private const val SESSION_TOKEN = CloudSecrets.SESSION_TOKEN
}
