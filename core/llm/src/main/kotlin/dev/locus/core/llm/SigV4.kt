package dev.locus.core.llm

import java.util.Locale
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** AWS credentials for request signing: an access key pair and, for temporary credentials, the session token. */
data class AwsCredentials(val accessKeyId: String, val secretAccessKey: String, val sessionToken: String? = null) {
    override fun toString(): String = "AwsCredentials($accessKeyId, ***)"
}

/**
 * AWS Signature Version 4 for header-signed requests, hand-written on `javax.crypto` (no AWS SDK):
 * https://docs.aws.amazon.com/IAM/latest/UserGuide/create-signed-request.html. Checked against AWS's published test
 * suite (`post-vanilla`, `get-vanilla-with-session-token`, `post-x-www-form-urlencoded`, SigV4Test).
 *
 * Only what Locus sends is supported: an absolute path with no characters that need escaping and no query.
 */
object SigV4 {
    const val ALGORITHM = "AWS4-HMAC-SHA256"
    const val DATE_HEADER = "x-amz-date"
    const val TOKEN_HEADER = "x-amz-security-token"

    private val AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC)

    /**
     * The headers to add to a request: `x-amz-date`, `x-amz-security-token` when there's a session token, and
     * `Authorization`. [headers] are the request's other headers to sign (lowercase names); `host` must be among them.
     */
    fun sign(
        method: String,
        path: String,
        headers: Map<String, String>,
        payload: ByteArray,
        credentials: AwsCredentials,
        region: String,
        service: String,
        now: Instant,
    ): Map<String, String> {
        val amzDate = AMZ_DATE.format(now)
        val added = buildMap {
            put(DATE_HEADER, amzDate)
            credentials.sessionToken?.takeIf { it.isNotBlank() }?.let { put(TOKEN_HEADER, it) }
        }
        val signed = (headers.mapKeys { it.key.lowercase() } + added).toSortedMap()
        val signedNames = signed.keys.joinToString(";")
        val canonical = canonicalRequest(method, path, signed, signedNames, hex(sha256(payload)))
        val scope = "${amzDate.take(DATE_LENGTH)}/$region/$service/aws4_request"
        val stringToSign = "$ALGORITHM\n$amzDate\n$scope\n${hex(sha256(canonical.toByteArray()))}"
        val signature = hex(hmac(signingKey(credentials.secretAccessKey, amzDate.take(DATE_LENGTH), region, service), stringToSign))
        return added + ("Authorization" to "$ALGORITHM Credential=${credentials.accessKeyId}/$scope, SignedHeaders=$signedNames, Signature=$signature")
    }

    internal fun canonicalRequest(method: String, path: String, signed: Map<String, String>, signedNames: String, payloadHash: String): String {
        val headerLines = signed.entries.joinToString("") { (k, v) -> "$k:${v.trim().replace(SPACES, " ")}\n" }
        return "$method\n${path.ifEmpty { "/" }}\n\n$headerLines\n$signedNames\n$payloadHash"
    }

    private fun signingKey(secret: String, date: String, region: String, service: String): ByteArray {
        val kDate = hmac("AWS4$secret".toByteArray(), date)
        val kRegion = hmac(kDate, region)
        val kService = hmac(kRegion, service)
        return hmac(kService, "aws4_request")
    }

    private fun hmac(key: ByteArray, data: String): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data.toByteArray())

    internal fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private const val DATE_LENGTH = 8
    private val SPACES = Regex(" +")
}
