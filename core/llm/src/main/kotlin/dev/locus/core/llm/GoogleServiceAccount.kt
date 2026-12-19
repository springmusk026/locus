package dev.locus.core.llm

import dev.locus.core.model.CloudSecrets
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Parameters
import io.ktor.http.isSuccess
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * A Google Cloud service-account key (the JSON file the console downloads), used to mint OAuth access tokens for
 * Vertex AI on the phone: a JWT signed with the key (RS256) is exchanged at Google's token endpoint, as
 * https://developers.google.com/identity/protocols/oauth2/service-account#httprest describes. The key stays in the
 * provider's encrypted secret; only the signed JWT and the minted token leave the phone, and only to Google.
 */
class GoogleServiceAccount private constructor(
    val clientEmail: String,
    val privateKeyId: String,
    val projectId: String?,
    private val privateKey: PrivateKey,
) {
    override fun toString(): String = "GoogleServiceAccount($clientEmail)"

    /** The account's tokens and lock are kept under this: the key file's identity, not the key. */
    internal val cacheId: String get() = "$clientEmail/$privateKeyId"

    /** The signed JWT assertion for the token request, issued at [nowSeconds] and good for an hour. */
    fun assertion(nowSeconds: Long): String {
        val header = buildJsonObject { put("alg", "RS256"); put("typ", "JWT"); put("kid", privateKeyId) }
        val claims = buildJsonObject {
            put("iss", clientEmail)
            put("scope", SCOPE)
            put("aud", TOKEN_URI)
            put("iat", nowSeconds)
            put("exp", nowSeconds + LIFETIME_SECONDS)
        }
        val input = "${b64(header.toString().toByteArray())}.${b64(claims.toString().toByteArray())}"
        val signature = Signature.getInstance("SHA256withRSA").apply { initSign(privateKey); update(input.toByteArray()) }.sign()
        return "$input.${b64(signature)}"
    }

    companion object {
        const val TOKEN_URI = CloudSecrets.GOOGLE_TOKEN_URI
        const val SCOPE = "https://www.googleapis.com/auth/cloud-platform"
        private const val LIFETIME_SECONDS = 3600L
        private const val GRANT_TYPE = "urn:ietf:params:oauth:grant-type:jwt-bearer"

        /** Refresh this long before a token runs out, so a long stream never starts on an expiring token. */
        internal const val REFRESH_MARGIN_SECONDS = 300L

        /** How long a token request may take in all: a stalled one fails instead of holding its account's lock. */
        internal const val TOKEN_TIMEOUT_MS = 30_000L

        /** Minted tokens and when they expire (epoch seconds), by [cacheId]. */
        private val cache = ConcurrentHashMap<String, Pair<String, Long>>()

        /** One lock per account: a slow sign-in for one key never holds up another provider's. */
        private val locks = ConcurrentHashMap<String, Mutex>()

        /** Whether [secret] looks like JSON (a key file) rather than a pasted access token. */
        fun looksLikeJson(secret: String): Boolean = secret.trimStart().startsWith("{")

        /**
         * [json] as a service account, or an [LlmException] saying what's wrong. Only keys whose `token_uri` is
         * Google's own endpoint are accepted, so a crafted file can't send the signed assertion elsewhere.
         */
        fun parse(json: String): GoogleServiceAccount {
            val o = runCatching { LlmJson.parseToJsonElement(json) as JsonObject }.getOrNull()
                ?: refuse("The Vertex AI key isn't valid JSON. Paste the whole service-account key file.")
            if (o.string("type") != "service_account") refuse("That JSON isn't a service-account key (its \"type\" isn't \"service_account\").")
            val tokenUri = o.string("token_uri") ?: TOKEN_URI
            if (tokenUri != TOKEN_URI) refuse("The service-account key names a token address other than Google's ($TOKEN_URI); Locus won't use it.")
            val email = o.string("client_email") ?: refuse("The service-account key has no client_email.")
            val pem = o.string("private_key") ?: refuse("The service-account key has no private_key.")
            val key = runCatching { rsaKey(pem) }.getOrNull() ?: refuse("The service-account key's private_key can't be read.")
            return GoogleServiceAccount(email, o.string("private_key_id").orEmpty(), o.string("project_id"), key)
        }

        private fun refuse(message: String): Nothing = throw LlmException(message)

        /**
         * An access token for [account], from the cache while it has more than [REFRESH_MARGIN_SECONDS] left, else
         * minted at Google's token endpoint. [clock] gives epoch seconds (tests pass their own); it is read after the
         * account's lock is taken, so a wait for another request's token doesn't leave a stale time behind.
         *
         * The request has its own [TOKEN_TIMEOUT_MS] limit and carries [NoProviderHeaders]: a provider's extra headers
         * (a gateway's `Authorization` among them) are for the provider, never for Google.
         */
        suspend fun accessToken(http: HttpClient, account: GoogleServiceAccount, clock: () -> Long = ::epochSeconds): String =
            locks.getOrPut(account.cacheId) { Mutex() }.withLock {
                val id = account.cacheId
                val nowSeconds = clock()
                cache[id]?.takeIf { it.second - nowSeconds > REFRESH_MARGIN_SECONDS }?.let { return@withLock it.first }
                val response = http.post(TOKEN_URI) {
                    timeout { requestTimeoutMillis = TOKEN_TIMEOUT_MS }
                    attributes.put(NoProviderHeaders, Unit)
                    setBody(FormDataContent(Parameters.build { append("grant_type", GRANT_TYPE); append("assertion", account.assertion(nowSeconds)) }))
                }
                val text = response.bodyAsText()
                if (!response.status.isSuccess()) {
                    throw httpError("Google sign-in for Vertex AI", response.status.value, text.take(ERROR_CHARS), null)
                }
                val body = runCatching { LlmJson.parseToJsonElement(text) as JsonObject }.getOrNull()
                val token = body?.string("access_token") ?: throw LlmException("Google didn't return an access token for the service account.")
                val expiresIn = body["expires_in"]?.jsonPrimitive?.longOrNull ?: LIFETIME_SECONDS
                cache[id] = token to nowSeconds + expiresIn
                token
            }

        /**
         * Forgets [account]'s minted token after Vertex refused it (401: revoked, or the key was disabled), so the next
         * [accessToken] mints a new one. With [token], only when that is still the cached one: a token another request
         * has just minted stays.
         */
        fun invalidate(account: GoogleServiceAccount, token: String? = null) {
            val id = account.cacheId
            val cached = cache[id] ?: return
            if (token == null || cached.first == token) cache.remove(id, cached)
        }

        /** Forgets minted tokens (tests). */
        internal fun clearCache() = cache.clear()

        private fun epochSeconds(): Long = System.currentTimeMillis() / MILLIS

        private fun rsaKey(pem: String): PrivateKey =
            KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.getMimeDecoder().decode(pemBody(pem))))

        private fun pemBody(pem: String): String = pem.lines().filterNot { it.startsWith("-----") }.joinToString("").filterNot(Char::isWhitespace)

        private fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        private const val MILLIS = 1000L
        private const val ERROR_CHARS = 2000
    }
}
