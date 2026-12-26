package dev.locus.core.llm

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [SigV4] against AWS's published SigV4 test suite (awslabs/aws-c-auth, tests/aws-signing-test-suite/v4): the
 * suite's example credentials (not a real key), us-east-1, service "service", 2015-08-30T12:36:00Z.
 */
class SigV4Test {
    private val keys = AwsCredentials("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY")
    private val time = Instant.parse("2015-08-30T12:36:00Z")
    private val host = mapOf("host" to "example.amazonaws.com")

    private fun sign(method: String, headers: Map<String, String>, body: String, credentials: AwsCredentials = keys) =
        SigV4.sign(method, "/", headers, body.toByteArray(), credentials, "us-east-1", "service", time)

    @Test
    fun `post-vanilla`() {
        val out = sign("POST", host, "")
        assertEquals("20150830T123600Z", out["x-amz-date"])
        assertEquals(
            "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20150830/us-east-1/service/aws4_request, SignedHeaders=host;x-amz-date, " +
                "Signature=5da7c1a2acd57cee7505fc6676e4e544621c30862966e37dddb68e92efbe5d6b",
            out["Authorization"],
        )
    }

    @Test
    fun `get-vanilla-with-session-token signs and sends the token`() {
        val token = "6e86291e8372ff2a2260956d9b8aae1d763fbf315fa00fa31553b73ebf194267"
        val out = sign("GET", host, "", keys.copy(sessionToken = token))
        assertEquals(token, out["x-amz-security-token"])
        assertEquals(
            "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20150830/us-east-1/service/aws4_request, SignedHeaders=host;x-amz-date;x-amz-security-token, " +
                "Signature=07ec1639c89043aa0e3e2de82b96708f198cceab042d4a97044c66dd9f74e7f8",
            out["Authorization"],
        )
    }

    @Test
    fun `post-x-www-form-urlencoded hashes the body and sorts the signed headers`() {
        val body = "Param1=value1"
        val headers = host + mapOf(
            "Content-Type" to "application/x-www-form-urlencoded",
            "Content-Length" to "13",
            "x-amz-content-sha256" to SigV4.hex(SigV4.sha256(body.toByteArray())),
        )
        val out = sign("POST", headers, body)
        assertEquals(
            "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20150830/us-east-1/service/aws4_request, " +
                "SignedHeaders=content-length;content-type;host;x-amz-content-sha256;x-amz-date, " +
                "Signature=d3875051da38690788ef43de4db0d8f280229d82040bfac253562e56c3f20e0b",
            out["Authorization"],
        )
    }

    @Test
    fun `the canonical request matches the suite's`() {
        val canonical = SigV4.canonicalRequest(
            "POST", "/", sortedMapOf("host" to "example.amazonaws.com", "x-amz-date" to "20150830T123600Z"), "host;x-amz-date",
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        )
        assertEquals(
            "POST\n/\n\nhost:example.amazonaws.com\nx-amz-date:20150830T123600Z\n\nhost;x-amz-date\ne3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            canonical,
        )
    }

    @Test
    fun `credentials never print their secret`() {
        assertEquals(false, keys.toString().contains(keys.secretAccessKey))
    }

    @Test
    fun `the signature is the same while the app is in Arabic, which writes other digits`() {
        val before = java.util.Locale.getDefault()
        val english = sign("POST", host, "")
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG"))
            assertEquals(english, sign("POST", host, ""))
        } finally {
            java.util.Locale.setDefault(before)
        }
    }
}
