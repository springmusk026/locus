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
 * - Bedrock: each request goes to the endpoint its model is served on ([AnthropicCloud.Bedrock.endpoint]). On
 *   `bedrock-mantle` a Bedrock API key goes as `Authorization: Bearer` (the docs: "pass the token in the x-api-key
 *   header or as Authorization: Bearer"); on `bedrock-runtime` as `x-api-key`, as AWS's Messages API samples send it.
 *   AWS access keys, stored as [CloudSecrets.awsKeys], sign the request with SigV4 for that endpoint's host and
 *   service in the provider's region.
 * - Vertex: a service-account key file mints OAuth tokens ([GoogleServiceAccount]); any other text is an access token
 *   used as it is (`gcloud auth print-access-token`, good for about an hour).
 */
internal object AnthropicCloudAuth {
    /** Where the Messages request for [model] goes on [cloud]. */
    fun url(cloud: AnthropicCloud, model: String): String = when (cloud) {
        is AnthropicCloud.Bedrock -> cloud.endpoint(model).url
        is AnthropicCloud.Vertex -> "${cloud.baseUrl}/$model:streamRawPredict"
    }

    /**
     * The headers that carry [secret] for a POST of [body] for [model] to [cloud], at [now] (SigV4's clock). Every credential is
     * read [CloudSecrets.cleanCredential]ed, so a key saved with a line break where it wrapped (before typed keys were
     * cleaned) just works. A value still holding a character outside printable ASCII (an accented letter, a zero-width
     * space) is refused with an [LlmException] that doesn't quote it: Ktor's own header error would put the whole value
     * in the message the chat shows.
     */
    suspend fun headers(
        http: HttpClient,
        cloud: AnthropicCloud,
        secret: String,
        body: ByteArray,
        now: Instant = Instant.now(),
        model: String = "",
    ): Map<String, String> = sendable(cloud, credentialHeaders(http, cloud, secret, body, now, model))

    private suspend fun credentialHeaders(http: HttpClient, cloud: AnthropicCloud, secret: String, body: ByteArray, now: Instant, model: String): Map<String, String> =
        when (cloud) {
            is AnthropicCloud.Bedrock -> bedrockHeaders(cloud.endpoint(model), cloud.region, secret, body, now)
            is AnthropicCloud.Vertex -> {
                val token = if (GoogleServiceAccount.looksLikeJson(secret)) {
                    GoogleServiceAccount.accessToken(http, GoogleServiceAccount.parse(secret))
                } else {
                    CloudSecrets.cleanCredential(secret)
                }
                mapOf("Authorization" to "Bearer $token")
            }
        }

    private fun bedrockHeaders(endpoint: AnthropicCloud.BedrockEndpoint, region: String, secret: String, body: ByteArray, now: Instant): Map<String, String> {
        val keys = awsKeys(secret)
        return when {
            keys != null -> SigV4.sign("POST", AnthropicCloud.MESSAGES_PATH, mapOf("host" to endpoint.host), body, keys, region, endpoint.service, now)
            endpoint.runtime -> mapOf("x-api-key" to CloudSecrets.cleanCredential(secret))
            else -> mapOf("Authorization" to "Bearer ${CloudSecrets.cleanCredential(secret)}")
        }
    }

    /** [headers] when every value is printable ASCII (0x20 to 0x7E), else an error that names the platform, never the value. */
    internal fun sendable(cloud: AnthropicCloud, headers: Map<String, String>): Map<String, String> {
        if (headers.values.all { v -> v.all { it in PRINTABLE } }) return headers
        val platform = if (cloud is AnthropicCloud.Bedrock) "Amazon Bedrock" else "Vertex AI"
        throw LlmException(
            "The saved $platform credential has a character that can't be sent (such as an accented letter or an invisible space). " +
                "Paste it again in Settings → Models and network (on one line, with nothing around it).",
            kind = LlmFailure.AUTH,
        )
    }

    /** Whether a 401 from [cloud] may only mean a stale minted token, worth one more try: Vertex with a service-account key. */
    fun mintsTokens(cloud: AnthropicCloud, secret: String): Boolean = cloud is AnthropicCloud.Vertex && GoogleServiceAccount.looksLikeJson(secret)

    /**
     * After [cloud] refused the request sent with [sent] headers (401): forgets the token minted for [secret], so the
     * next [headers] mints a new one. Nothing to forget for any other credential.
     */
    fun invalidate(cloud: AnthropicCloud, secret: String, sent: Map<String, String>?) {
        if (!mintsTokens(cloud, secret)) return
        val token = sent?.get("Authorization")?.removePrefix("Bearer ")
        GoogleServiceAccount.invalidate(GoogleServiceAccount.parse(secret), token)
    }

    /** AWS access keys stored as JSON, or null when [secret] is a Bedrock API key. A JSON object without both keys is an error. */
    fun awsKeys(secret: String): AwsCredentials? {
        if (!secret.trimStart().startsWith("{")) return null
        val o = runCatching { LlmJson.parseToJsonElement(secret) as JsonObject }.getOrNull()
        val id = o?.string(ACCESS_KEY_ID)?.let(CloudSecrets::cleanCredential).orEmpty()
        val key = o?.string(SECRET_ACCESS_KEY)?.let(CloudSecrets::cleanCredential).orEmpty()
        if (id.isEmpty() || key.isEmpty()) throw LlmException("The saved AWS access keys are incomplete. Enter the access key ID and secret access key again in Settings → Models and network.")
        return AwsCredentials(id, key, o?.string(SESSION_TOKEN)?.let(CloudSecrets::cleanCredential)?.takeIf { it.isNotEmpty() })
    }

    private val PRINTABLE = ' '..'~'
    private const val ACCESS_KEY_ID = CloudSecrets.ACCESS_KEY_ID
    private const val SECRET_ACCESS_KEY = CloudSecrets.SECRET_ACCESS_KEY
    private const val SESSION_TOKEN = CloudSecrets.SESSION_TOKEN
}
