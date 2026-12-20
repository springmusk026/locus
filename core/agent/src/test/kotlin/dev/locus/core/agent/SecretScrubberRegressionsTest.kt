package dev.locus.core.agent

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Passwords the credential rule let through once it excluded code and placeholders (#714): values that start with
 * `$`, `{`, `<` or `%`, letters-only passwords in connection strings, spaced INI lines and dotted values. The code and
 * placeholder shapes it was written for stay as they are.
 */
class SecretScrubberRegressionsTest {
    private val scrubber = SecretScrubber()
    private val label = SecretScrubber.SECRET

    /** Each line with the password in it. */
    private val redacted = listOf(
        // a. Starts like a placeholder or code, isn't one.
        "DB_PASSWORD=\$Up3rS3cret!" to "\$Up3rS3cret!",
        "password={k9#Qw7zP" to "{k9#Qw7zP",
        "password=<x9Lk!2pq" to "<x9Lk!2pq",
        "password=%Tg7&kq2Z" to "%Tg7&kq2Z",
        "password: \"\$Up3rS3cret!\"" to "\$Up3rS3cret!",
        // b. Letters only, in a connection string.
        "Server=db;User Id=sa;Password=myPassword;" to "myPassword",
        "\"ConnectionString\": \"Server=db;Password=hunter;\"" to "hunter",
        "Password=myPassword;Server=db;" to "myPassword",
        // c. Spaced INI, TOML and properties lines.
        "password = correcthorse" to "correcthorse",
        "secret = SuperSecret" to "SuperSecret",
        "[db]\nuser = sa\npassword = correcthorse\nhost = db\n" to "correcthorse",
        "db.password = correcthorse # local" to "correcthorse",
        // d. Dotted values with no space after `=`.
        "DB_PASSWORD=john.doe2024" to "john.doe2024",
        "password=my.pass1" to "my.pass1",
        "export DB_PASSWORD=john.doe2024" to "john.doe2024",
        // A `$` name in mixed case with digits isn't a variable.
        "password=\$Hunter2Pass" to "\$Hunter2Pass",
        "DB_PASSWORD=\$Tr0ub4dor" to "\$Tr0ub4dor",
    )

    /** Code and placeholders that name a credential: unchanged. */
    private val kept = listOf(
        "password=self.password",
        "password = self.password",
        "self.password = password",
        "DB_PASSWORD=\${DB_PASSWORD}",
        "DB_PASSWORD=\$DB_PASSWORD",
        "password: \"\${DB_PASSWORD}\"",
        "api_key: <your key>",
        "password: {{ secret }}",
        "password={{ secret }}",
        "password=%s",
        "password=%d",
        "login(password: String)",
        "password = password)",
        "max_tokens: 4096",
        "token = response",
        "val token: String",
        "Set GITHUB_TOKEN in CI",
        "password: z.string()",
        "token: prefs.token",
        "token=prefs.token",
        "token = getToken()",
        "secret=process.env.KEY",
        "val secret = config.get2()",
        "Server=db;Port=1433;",
        "password=\$password",
        "password=\$dbPassword",
        "<Login password={password} />",
        "token={token}",
        "\"password={password}\"",
    )

    @Test
    fun `passwords the rule once let through are redacted`() {
        val failures = redacted.mapNotNull { (text, password) ->
            val out = scrubber.scrub(text)
            "$text -> $out".takeIf { password in out || label !in out }
        }
        assertTrue(failures.isEmpty(), "not redacted:\n" + failures.joinToString("\n"))
    }

    @Test
    fun `placeholders and code that name a credential are left as they are`() {
        val failures = kept.mapNotNull { text -> scrubber.scrub(text).takeIf { it != text }?.let { "$text -> $it" } }
        assertTrue(failures.isEmpty(), "changed:\n" + failures.joinToString("\n"))
    }
}
