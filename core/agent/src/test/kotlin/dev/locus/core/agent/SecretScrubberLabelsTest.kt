package dev.locus.core.agent

import dev.locus.core.agent.integrations.SiteSafety
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Credentials by their names in env files, config and JSON, Stripe keys, and the prose and code left alone (#684). */
class SecretScrubberLabelsTest {
    private val scrubber = SecretScrubber()
    private val secret = SecretScrubber.SECRET

    // Built from pieces so a secret scanner doesn't flag the test file.
    private val stripeLive = "sk_" + "live_" + "51HfakeFAKEfake0123456789abcdEFGH"

    @Test
    fun `cat of an env file keeps the names and loses the values`() {
        val env = "$ cat .env\nDB_HOST=localhost\nDB_PASSWORD=hunter2hunter2\nSTRIPE_SECRET_KEY=$stripeLive\nDEBUG=true\n"
        val out = scrubber.scrub(env)
        assertEquals("$ cat .env\nDB_HOST=localhost\nDB_PASSWORD=$secret\nSTRIPE_SECRET_KEY=$secret\nDEBUG=true\n", out)
    }

    @Test
    fun `prefixed names, suffixed labels and bare tokens lose their values`() {
        val cases = listOf(
            "DB_PASSWORD=hunter2hunter2" to "DB_PASSWORD=$secret",
            "CLIENT_SECRET=s3cr3t-value" to "CLIENT_SECRET=$secret",
            "OPENAI_API_KEY=abcdef123456ghijkl" to "OPENAI_API_KEY=$secret",
            "GITHUB_TOKEN=abc123def456ghi" to "GITHUB_TOKEN=$secret",
            "export MY_APP_DB_PASSWORD='correcthorse'" to "export MY_APP_DB_PASSWORD='$secret'",
            "secret_key=abc123def456" to "secret_key=$secret",
            "{\"private_key_id\": \"0123456789abcdef0123\"}" to "{\"private_key_id\": \"$secret\"}",
            "client_secret=abcdefgh1234" to "client_secret=$secret",
            "token: abcdef123456" to "token: $secret",
            "{\"token\": \"abcdefghijkl\"}" to "{\"token\": \"$secret\"}",
            "password = \"correcthorse\"" to "password = \"$secret\"",
            "mysql --password=hunter2hunter2 -u root" to "mysql --password=$secret -u root",
            "DB_PASSWORD=correcthorse" to "DB_PASSWORD=$secret",
            "password: s3cr3t-value" to "password: $secret",
            "x-goog-api-key: AbCdEf0123456789" to "x-goog-api-key: $secret",
            "auth_token := \"abcdef123456\"" to "auth_token := \"$secret\"",
            // YAML and compose files: a one-word value after `name: ` is the value (scrubbed before #684 too).
            "password: changeme" to "password: $secret",
            "  secret: mysupersecret" to "  secret: $secret",
        )
        for ((text, expected) in cases) assertEquals(expected, scrubber.scrub(text), text)
    }

    @Test
    fun `Stripe secret and restricted keys are removed wherever they are`() {
        for (kind in listOf("sk_live_", "sk_test_", "rk_live_", "rk_test_")) {
            val key = kind + "51HfakeFAKEfake0123456789"
            assertEquals("use $secret now", scrubber.scrub("use $key now"), kind)
        }
        assertEquals("pk_live_51HfakeFAKEfake0123456789", scrubber.scrub("pk_live_51HfakeFAKEfake0123456789"))
        // The deploy guard scans files for the same shapes.
        assertNotNull(SiteSafety.tokenAt("const stripe = Stripe('$stripeLive');"))
    }

    @Test
    fun `prose and code that name credentials are left byte for byte`() {
        val texts = listOf(
            "max_tokens: 4096",
            "\"max_tokens\": 1024",
            "{\"model\": \"x\", \"max_tokens\": 1024, \"input_tokens\": 123456, \"token_count\": 99999999}",
            "val token: String = prefs.token",
            "fun login(password: String)",
            "fun login(password: String, token: String?): Session",
            "token: string;",
            "interface Props { token: string; password?: string }",
            "password: z.string().min(8)",
            "const secretKey = process.env.SECRET_KEY",
            "os.environ[\"DB_PASSWORD\"]",
            "if (token == null) return",
            "if (token != null && password === confirm) save()",
            "The password field is required.",
            "Set GITHUB_TOKEN in your CI secrets.",
            "## Tokens and secrets\n\nEach **token** counts toward the limit. Keep your secret safe: never paste it here.\n" +
                "The `password` field is optional; see [API keys](https://example.com/api-keys). Password: at least eight characters.",
            "tokenizer=bert-base-uncased",
            "tokenizer: AutoTokenizer.from_pretrained(name)",
            "val token = response",
            "login(password = password)",
            "token := getToken()",
            "password: \${DB_PASSWORD}",
            "password=\$DB_PASSWORD",
            "api_key: <your API key>",
            "secret: {{ secrets.API_KEY }}",
            "password: Password?",
            "token: AuthToken | null",
            "\"token\": null",
            "token is [secret] here",
            "password=[redacted]",
            "const token = req.headers.authorization?.split(' ')[1]",
            "private val apiKey: String by lazy { BuildConfig.API_KEY }",
            "secrets: inherit",
            "self.password = password",
            "headers: { Authorization: `Bearer \${token}` }",
        )
        for (text in texts) assertEquals(text, scrubber.scrub(text))
    }

    @Test
    fun `a private key in a JSON field still goes whole, not just its first word`() {
        val lines = "MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQDfakefakefake01"
        val out = scrubber.scrub("{\"private_key\": \"-----BEGIN PRIVATE KEY-----\\n$lines\\n-----END PRIVATE KEY-----\\n\"}")
        assertFalse(lines in out, out)
        assertTrue(out.startsWith("{\"private_key\": \"$secret"), out)
    }
}
