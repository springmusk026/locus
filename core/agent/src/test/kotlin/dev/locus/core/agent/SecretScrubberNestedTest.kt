package dev.locus.core.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

/** Credentials under another credential's name, and vault values as JSON writes them. Every value here is fake. */
class SecretScrubberNestedTest {
    private val scrubber = SecretScrubber()
    private val awsSecret = "wJalrXUtnFEMI/K7MDENG/" + "bPxRfiCYFAKEFAKEKEY"

    @Test
    fun `a value stays hidden under a nested name, and the names stay`() {
        val cases = listOf(
            "secret:\n  password: hunter2hunter2" to "secret:\n  password: [secret]",
            "password:\n  token: hunter2hunter2\n" to "password:\n  token: [secret]\n",
            "db_password:\r\n    api_key: \"hunter2hunter2\"" to "db_password:\r\n    api_key: \"[secret]\"",
            "secret:\n  \"password\": \"hunter2 hunter2\"" to "secret:\n  \"password\": \"[secret] hunter2\"",
            "secret:\n  password = hunter2hunter2" to "secret:\n  password = [secret]",
            "token:\n  secret:\n    password: hunter2hunter2" to "token:\n  secret:\n    password: [secret]",
            "secret: {password: hunter2hunter2, user: bob}" to "secret: {password: [secret], user: bob}",
            "secret:\n  aws_secret_access_key: $awsSecret" to "secret:\n  aws_secret_access_key: [secret]",
            "token:\n  sessionToken: abcdefghijklmnop1234" to "token:\n  sessionToken: [secret]",
        )
        for ((text, expected) in cases) {
            assertEquals(expected, scrubber.scrub(text), text)
            assertEquals(expected, scrubber.scrub(expected), "twice: $text")
        }
    }

    @Test
    fun `a name and a value on one line after another name are hidden together`() {
        val cases = listOf(
            "secret: password: hunter2hunter2 ok" to "secret: [secret] ok",
            "password=x1y2-token: 'hunter2hunter2'" to "password=[secret]'",
            "Bearer access-token: hunter2hunter2" to "Bearer [secret]",
        )
        for ((text, expected) in cases) assertEquals(expected, scrubber.scrub(text), text)
    }

    @Test
    fun `a value under a name that could be a value itself is hidden with it`() {
        val cases = listOf(
            "secret:\n  x9Kq-token: hunter2hunter2" to "secret:\n  [secret]",
            "secret:\n  WOeTrGXtoken: hunter2hunter2" to "secret:\n  [secret]",
            "secret:\n  xkqtoken: hunter2hunter2" to "secret:\n  [secret]",
            "secret:\n  X-Api-Key: hunter2hunter2" to "secret:\n  X-Api-Key: [secret]",
            "secret:\n  DB_PASSWORD: hunter2hunter2" to "secret:\n  DB_PASSWORD: [secret]",
            "secret:\n  clientSecret: hunter2hunter2" to "secret:\n  clientSecret: [secret]",
        )
        for ((text, expected) in cases) assertEquals(expected, scrubber.scrub(text), text)
    }

    @Test
    fun `a nested name stays before a scheme and its hidden credential`() {
        val cases = listOf(
            "secret:\n  password: Bearer abcdefgh1234" to "secret:\n  password: Bearer [secret]",
            "token:\n  authorization: Basic opensesame" to "token:\n  authorization: Basic [secret]",
            "secret: {\"authorization\": \"Bearer abcdefgh1234\"}" to "secret: {\"authorization\": \"Bearer [secret]\"}",
            "secret:\n  x9Kq-token: Bearer abcdefgh1234" to "secret:\n  [secret] Bearer [secret]",
        )
        for ((text, expected) in cases) {
            assertEquals(expected, scrubber.scrub(text), text)
            assertEquals(expected, scrubber.scrub(expected), "twice: $text")
        }
        assertEquals("token:\n  authorization: Bearer [redacted]", SecretScrubber(patternLabel = "[redacted]").scrub("token:\n  authorization: Bearer abcdefgh1234"))
    }

    @Test
    fun `a value that is or starts with no-break spaces goes`() {
        assertEquals("password=[secret]", scrubber.scrub("password=" + "\u00A0".repeat(8)))
        assertEquals("password=[secret]", scrubber.scrub("password=\u2028hunter2hunter2"))
    }

    @Test
    fun `a private key in brackets goes whole`() {
        val key = "-----BEGIN PRIVATE KEY-----\nMIIEvQIBADANBgkqhkiG9w0BAQEFAASC\n-----END PRIVATE KEY-----"
        assertEquals("secret: [secret][secret]}", scrubber.scrub("secret: {$key}"))
        assertEquals("secret:\n  private_key: [secret][secret]", scrubber.scrub("secret:\n  private_key: [$key"))
    }

    @Test
    fun `a value on the line after its name stays hidden`() {
        assertEquals("password:\n  [secret]\n", scrubber.scrub("password:\n  hunter2hunter2\n"))
        assertEquals("\"password\":\n  \"[secret]\"", scrubber.scrub("\"password\":\n  \"hunter2hunter2\""))
        assertEquals("password:\n  [secret]", scrubber.scrub("password:\n  hunter2:hunter2"))
    }

    @Test
    fun `a nested value with invisible characters in it or its name stays hidden`() {
        assertEquals("secret:\n  password: [secret]", scrubber.scrub("secret:\n  password: hunter2\u200Bhunter2"))
        assertEquals("secret:\n  [secret] [secret]", scrubber.scrub("secret:\n  pass\u200Bword: hunter2hunter2"))
        assertEquals("sec\u200Bret:\n  password: [secret]", scrubber.scrub("sec\u200Bret:\n  password: hunter2hunter2"))
    }

    @Test
    fun `a vault value is hidden however JSON writes it, and the JSON stays valid`() {
        val value = "fa\"ke\\va/lue\n77-\u00E9"
        val vault = SecretScrubber(listOf(value))
        var json = JsonPrimitive("is $value!").toString()
        repeat(3) {
            var read = vault.scrub(json)
            repeat(it + 1) { read = Json.parseToJsonElement(read).jsonPrimitive.content }
            assertEquals("is [secret]!", read)
            json = JsonPrimitive(json).toString()
        }
        assertEquals("""{"a":"[secret]"}""", vault.scrub("""{"a":"fa\"ke\\va\/lue\n77-\u00e9"}"""))
        assertEquals("""{"a":"[secret]"}""", vault.scrub("""{"a":"\u0066a\"ke\u005cva\/lu\u200be\n77-\u00E9"}"""))
        assertEquals("""plain [secret] and "[secret]"""", vault.scrub("plain $value and ${JsonPrimitive(value)}"))
    }

    @Test
    fun `text with backslashes and no secret stays as it is`() {
        val vault = SecretScrubber(listOf("fa\"ke\\value-77"))
        for (text in listOf("""C:\new\table \u12 \uZZZZ \d+ \""", """{"a":"b\"c\\d\u0041"}""", "\\", "\\\\\\")) assertEquals(text, vault.scrub(text))
    }
}
