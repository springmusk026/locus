package dev.locus.core.agent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The credential shapes every scrubber shares ([SecretScrubber.TOKEN_SHAPES]). */
class SecretScrubberTest {
    private val scrubber = SecretScrubber()

    // Built from pieces so a secret scanner doesn't flag the test file.
    private val formats = mapOf(
        "Telegram bot token" to "123456789" + ":AAH" + "k3j4h5g6f7d8s9a0qwertyuiopasdfghjk",
        "Groq" to "gsk_" + "aB3dE5gH7jK9mN1pQ3sT5vW7yZ9bD1fH3jL5",
        "Hugging Face" to "hf_" + "aBcDeFgHiJkLmNoPqRsTuVwXyZ0123456789",
        "GitLab" to "glpat-" + "aB3dE5gH7jK9mN1pQ3sT",
        "Slack app token" to "xapp-" + "1-A0123456789-1234567890123-abcdef0123456789",
        "Slack webhook" to "https://hooks.slack.com/services/" + "T00000000/B00000000/XXXXXXXXXXXXXXXXXXXXXXXX",
        "Google OAuth" to "ya29." + "a0AfH6SMBxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx",
        "PEM private key" to "-----BEGIN PRIVATE KEY-----\nMIIEvQIBADANBgkqhkiG9w0BAQEFAASC\n-----END PRIVATE KEY-----",
        "JWT" to "eyJhbGciOiJIUzI1NiJ9" + ".eyJzdWIiOiIxMjM0NTY3ODkwIn0" + ".SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV",
        "AWS access key id" to "AKIA" + "IOSFODNN7EXAMPLE",
        "publishable key" to "pk-" + "live-aB3dE5gH7jK9mN1pQ3sT",
    )

    @Test
    fun `each credential format is removed`() {
        for ((name, token) in formats) {
            val out = scrubber.scrub("before $token after")
            assertFalse(token in out, "$name was not removed: $out")
            assertEquals("before ${SecretScrubber.SECRET} after", out, name)
        }
    }

    @Test
    fun `an Azure api-key header's value is removed, as a header line and in JSON`() {
        val key = "0123456789abcdef" + "0123456789abcdef"
        for (text in listOf("api-key: $key", "API-Key=$key", "{\"api-key\":\"$key\"}")) {
            val out = scrubber.scrub(text)
            assertFalse(key in out, "not removed: $out")
        }
    }

    @Test
    fun `a Telegram token inside an API address is removed`() {
        val token = formats.getValue("Telegram bot token")
        val out = scrubber.scrub("GET https://api.telegram.org/bot$token/getMe")
        assertFalse(token in out, out)
        assertFalse("AAHk3j4h5g6f7d8s9a0" in out, out)
    }

    @Test
    fun `ordinary text with colons and hyphens is left alone`() {
        val text = "At 12:34:56 the task-assessment-for-the-project ran; ratio 1234567:2 and risk-management-plan-final-version"
        assertEquals(text, scrubber.scrub(text))
    }

    // ---- AWS, Bedrock and cut-off private keys ---------------------------------------------------

    private val awsSecret = "wJalrXUtnFEMI/K7MDENG/" + "bPxRfiCYFAKEFAKEKEY"
    private val sessionToken = "IQoJb3JpZ2luX2VjEFAKE//////////" + "wEaCXVzLWVhc3QtMSJHMEUCIQDfake0123456789+abc="

    /** Each case is a text, and the secret value in it that must go. */
    private fun assertRemoved(cases: List<Pair<String, String>>) {
        for ((text, secret) in cases) {
            val out = scrubber.scrub(text)
            assertFalse(secret in out, "not removed from \"$text\": $out")
            assertTrue(SecretScrubber.SECRET in out, out)
        }
    }

    @Test
    fun `temporary and service AWS access key ids are removed`() {
        for (prefix in listOf("AKIA", "ASIA", "ABIA", "ACCA")) {
            val id = prefix + "IOSFODNN7FAKE123"
            assertEquals("key ${SecretScrubber.SECRET} used", scrubber.scrub("key $id used"), prefix)
        }
    }

    @Test
    fun `labelled AWS secret keys and session tokens are removed in every form`() {
        assertRemoved(
            listOf(
                "aws_secret_access_key = $awsSecret" to awsSecret,
                "AWS_SECRET_ACCESS_KEY=$awsSecret" to awsSecret,
                "{\"secretAccessKey\":\"$awsSecret\"}" to awsSecret,
                "secretAccessKey: $awsSecret" to awsSecret,
                "aws_session_token = $sessionToken" to sessionToken,
                "{\"sessionToken\": \"$sessionToken\"}" to sessionToken,
                "sessionToken=$sessionToken" to sessionToken,
                "x-amz-security-token: $sessionToken" to sessionToken,
                "{\"x-amz-security-token\":\"$sessionToken\"}" to sessionToken,
                "the key is aws_secret_access_key=$awsSecret." to awsSecret,
            ),
        )
        assertEquals("aws_secret_access_key = ${SecretScrubber.SECRET}", scrubber.scrub("aws_secret_access_key = $awsSecret"))
    }

    @Test
    fun `Bedrock API keys are removed without a Bearer in front`() {
        val longTerm = "ABSK" + "QmVkcm9ja0FQSUtleS1mYWtl" + "ZmFrZWZha2VmYWtlZmFrZWZha2VmYWtlZmFrZWZha2VmYWtlZmFrZWZha2VmYWtlZmFrZWZha2VmYWtlZmFrZWZha2U="
        val shortTerm = "bedrock-api-key-" + "YmVkcm9jay5hbWF6b25hd3MuY29tLz9BY3Rpb249" + "Q2FsbFdpdGhCZWFyZXJUb2tlbiZYLUFtei1GYWtlPWZha2VmYWtlZmFrZQ=="
        assertRemoved(listOf("AWS_BEARER_TOKEN_BEDROCK=$longTerm" to longTerm, "key: $longTerm" to longTerm, "export X=$shortTerm" to shortTerm, "\"$shortTerm\"" to shortTerm))
        assertEquals("use ${SecretScrubber.SECRET} now", scrubber.scrub("use $longTerm now"))
    }

    @Test
    fun `a private key block cut off before its END line is removed from BEGIN to the end of its base64`() {
        val lines = listOf("MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQDfakefakefake01", "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789abcdefghijklmnopqrstuvwx")
        val cut = "-----BEGIN PRIVATE KEY-----\n${lines[0]}\n${lines[1]}"
        assertEquals("log: ${SecretScrubber.SECRET}", scrubber.scrub("log: $cut"))
        assertEquals("log: ${SecretScrubber.SECRET}\n(truncated)", scrubber.scrub("log: $cut\n(truncated)"))
        // As a JSON string shows it, line breaks escaped.
        val escaped = "{\"private_key\":\"-----BEGIN RSA PRIVATE KEY-----\\n${lines[0]}\\n${lines[1]}"
        val out = scrubber.scrub(escaped)
        assertFalse(lines.any { it in out }, out)
        assertEquals("{\"private_key\":\"${SecretScrubber.SECRET}", out)
        // A whole block is still one [secret], as before.
        assertEquals("a ${SecretScrubber.SECRET} b", scrubber.scrub("a -----BEGIN PRIVATE KEY-----\n${lines[0]}\n-----END PRIVATE KEY----- b"))
    }

    @Test
    fun `words, prose, code, public keys and certificates that look a little like those are left alone`() {
        val texts = listOf(
            "ABSKILL is not a key, nor is ABSK alone or ABSKQmVkcm9ja0FQSUtleS1",
            "The sessionToken is refreshed every hour; set aws_session_token in the profile.",
            "val sessionToken = credentials.sessionToken",
            "sessionToken: string; secretAccessKey: string",
            "const sessionToken = getSessionTokenFromProvider();",
            "x-amz-security-token header is optional",
            "AKIASHORT and AKIA1234 are too short",
            "-----BEGIN PUBLIC KEY-----\nMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAfakefakefake\n-----END PUBLIC KEY-----",
            "-----BEGIN CERTIFICATE-----\nMIIDdzCCAl+gAwIBAgIEAgAAuTANBgkqhkiG9w0BAQUFADBafake\n",
            "for (key in map.keys) { if (key == \"bedrock-api-key\") println(key) }",
            "Use https://fonts.googleapis.com/css2?family=Inter for the font",
        )
        for (text in texts) assertEquals(text, scrubber.scrub(text))
    }

    @Test
    fun `a 40-character secret access key needs no digit, a session token still does`() {
        // Built from pieces so a secret scanner doesn't flag the test file.
        val noDigit = "wJalrXUtnFEMI/K+MDEN" + "G/bPxRfiCYFAKEFAKEKE"
        assertEquals(40, noDigit.length)
        assertRemoved(
            listOf(
                "aws_secret_access_key = $noDigit" to noDigit,
                "{\"secretAccessKey\":\"$noDigit\"}" to noDigit,
                "AWS_SECRET_ACCESS_KEY=$noDigit" to noDigit,
            ),
        )
        val left = listOf(
            "aws_secret_access_key = ${noDigit.dropLast(1)}",
            "aws_secret_access_key = ${noDigit}X",
            "aws_session_token = $noDigit",
            "secretAccessKey = credentials.secretAccessKey",
        )
        for (text in left) assertEquals(text, scrubber.scrub(text))
    }
}
