package dev.locus.core.data.backup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The review of #827's change: each finding, and the rule that a backup never keeps what the older cleaning removed. */
class CommandLineKeysReviewTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun gone(command: String?, args: List<String>, vararg secrets: String) {
        val (c, a) = CommandLineSecrets.local(command, args)
        val out = listOfNotNull(c) + a
        secrets.forEach { s -> assertFalse(out.any { s in it }, "$s left in $out") }
    }

    private fun kept(line: String) = assertEquals(line, CommandLineSecrets.line(line))

    @Test
    fun `what the older cleaning removed is still removed`() {
        // Findings 1, 3 and 4: each of these lost its key before #827.
        gone("ssh box \"srv --api-key a8f3k2m9x1\"", emptyList(), "a8f3k2m9x1")
        gone("bash -o pipefail -c \"npx srv --api-key abc123\"", emptyList(), "abc123")
        gone("su app -c 'srv --token abc123'", emptyList(), "abc123")
        gone("env FOO=1 sh -c 'srv --token abc123'", emptyList(), "abc123")
        gone("psql \"host=db password=abc12\"", emptyList(), "abc12")
        gone("npx srv # --api-key abc123", emptyList(), "abc123")
        gone("npx srv", listOf("-c", "# x\nnpx srv --api-key abc123"), "abc123")
        gone("npx srv # x\nnpx srv --api-key abc123", emptyList(), "abc123")
        gone("API_KEY_2=abc123def srv", emptyList(), "abc123def")
        gone("GITHUB_TOKEN_RO=abc123def srv", emptyList(), "abc123def")
        gone("srv --password2 hunter22", emptyList(), "hunter22")
        gone("srv --card-number 4111111111111111", emptyList(), "4111111111111111")
        gone("srv --dbpass hunter22", emptyList(), "hunter22")
    }

    @Test
    fun `a numbered password flag and a list of tokens lose their values, as before`() {
        gone("srv -password2 hunter2 -pass1 abc123", emptyList(), "hunter2", "abc123")
        gone("mysql -uroot -pin123 mydb", emptyList(), "in123")
        gone("srv --api-key #zz9pw", emptyList(), "zz9pw")
        gone("ssh box 'a; srv --api-key abc123'x'", emptyList(), "abc123")
        gone("srv --tokens hunter2 TOKENS=abc123", listOf("--tokens=zz9pw"), "hunter2", "abc123", "zz9pw")
    }

    @Test
    fun `finding 2 - an argument of several words is read word by word even when the whole word changed`() {
        gone(null, listOf("--api-key abc123 --password=hunter22"), "abc123", "hunter22")
    }

    @Test
    fun `finding 5 - JSON name and value pairs, command arrays and numbers in args`() {
        gone(null, listOf("--headers", "[{\"name\":\"X-API-Key\",\"value\":\"abc123\"}]"), "abc123")
        gone(null, listOf("--config", "{\"cmd\":[\"srv\",\"--token\",\"abc123\"]}"), "abc123")
        gone(null, listOf("--config", "{\"command\":\"srv\",\"args\":[\"--pin\",1234]}"), "1234")
        gone(null, listOf("--config {\"apiKey\": \"abc12\"}"), "abc12")
    }

    @Test
    fun `finding 6 - a header flag named for a credential loses its value, scheme kept`() {
        assertEquals("srv --auth-header \"Token REMOVED\"", CommandLineSecrets.line("srv --auth-header \"Token abc123def\""))
        assertEquals("srv --auth-header \"Bearer REMOVED\"", CommandLineSecrets.line("srv --auth-header \"Bearer abc123\""))
    }

    @Test
    fun `finding 8 - a dollar word that wouldn't expand is a value`() {
        assertEquals("srv --password REMOVED", CommandLineSecrets.line("srv --password '\$up3rS3cret'"))
        assertEquals(listOf("--password", "REMOVED"), CommandLineSecrets.args(listOf("--password", "\$up3rS3cret")))
    }

    @Test
    fun `finding 9 - a reader is kept only as a single command`() {
        gone("srv --token \"\$(cat ~/.token || echo abc123def)\"", emptyList(), "abc123def")
    }

    @Test
    fun `finding 10 - a query part without a value and a password of digits`() {
        assertEquals("https://h/mcp?REMOVED", ConnectorAddresses.scrub("https://h/mcp?Xy7Kp2Lm9Qr4St6Vw8Za"))
        assertEquals("postgresql://REMOVED", ConnectorAddresses.scrub("postgresql://admin:12345/x@db"))
    }

    @Test
    fun `harmless values stay`() {
        listOf(
            "npx -y -p @scope/pkg bin", "docker run -u 1000:1000 img", "srv --no-auth /workspace",
            "srv --ssh-key ~/.ssh/id_ed25519 --tls-key /etc/ssl/srv.key", "srv --rev 3f9a2b1c", "srv --commit=3f9a2b1c",
            "npm i git+https://github.com/x/y#3f9a2b1c3f9a2b1c3f9a2b1c3f9a2b1c3f9a2b1c", "npx github:x/y@3f9a2b1c", "uvx --from git+ssh://github.com/x/y@3f9a2b1c4d srv", "srv --prompt-tokens 200",
        ).forEach(::kept)
        assertEquals("srv --api-key REMOVED", CommandLineSecrets.line("srv --api-key /run/k"), "a path under an API key's name still goes")
    }

    @Test
    fun `a shell's tests, settings about a token and addresses with a port stay`() {
        listOf(
            "bash -c 'if [ \"\$X\" = 1 ]; then npx srv; fi'", "bash -c 'if [[ \"\$X\" == y ]]; then srv; fi'",
            "srv --token-audience https://api.example --cookie-jar /tmp/c --signature-algorithm RS256 --api-key-header X-API-Key",
            "TOKEN_REFRESH_SECONDS=300 srv", "srv http://gitea:3000/org/repo@abc1234 http://mcp:8080/users/@me",
        ).forEach(::kept)
    }

    @Test
    fun `a long hex token isn't taken for a git revision, nor a dashed word for a flag`() {
        val hex = "a94a8fe5ccb19ba61c4c0873d391e987982fbbd3"
        gone("srv https://h.example/cb#$hex https://h.example/u@$hex", emptyList(), hex)
        gone("srv --token -abcdefghij", emptyList(), "abcdefghij")
        gone("srv --auth-header abc123def", emptyList(), "abc123def")
        gone("srv --password -secret end", emptyList(), "secret")
        gone("srv --auth-header correct-horse-battery-staple", emptyList(), "horse")
        gone(null, listOf("--password", "\$correct_horse"), "correct_horse")
        gone("srv https://admin:12345/x9@db.example.com/p", emptyList(), "12345", "x9")
        gone("srv postgresql://first.last:12/x9@db", emptyList(), "12/x9")
    }

    @Test
    fun `finding 7 - a file with a duplicate member is written as parsed`() {
        val bytes = """{"id":"x","kind":"mcp","name":"X","description":"d","local":{"command":"srv --api-key abc123"},"local":{"command":"srv"}}"""
        val out = ConnectorAddresses.scrubFile(bytes.encodeToByteArray())!!.decodeToString()
        assertFalse("abc123" in out, out)
    }

    @Test
    fun `finding 13 - a connector whose address or command was dropped is named`() {
        val home = tmp.newFolder("agent-home")
        File(home, "connectors").mkdirs()
        File(home, "connectors/a.json").writeText("""{"id":"a","kind":"mcp","name":"Dropped","description":"d"}""")
        File(home, "connectors/b.json").writeText("""{"id":"b","kind":"mcp","name":"NoCommand","description":"d","local":{"args":[]}}""")
        File(home, "connectors/c.json").writeText("""{"id":"c","kind":"mcp","name":"Fine","description":"d","local":{"command":"uvx srv"}}""")
        assertEquals(listOf("Dropped", "NoCommand"), RestoredConnectors.missing(home))
        assertTrue(Json.parseToJsonElement(File(home, "connectors/c.json").readText()) is JsonObject)
    }

    @Test
    fun `findings 11 and 12 - the notice's record can't hold a restore or its cleanup up`() {
        val root = tmp.newFolder()
        val failing = object : RestoreFs() {
            override fun write(file: File, text: String) {
                if (file.name == "CONNECTORS_MISSING" || file.name == "restore-connectors") throw IOException("disk full")
                super.write(file, text)
            }
        }
        fun restore() = PendingRestore(
            File(root, "no_backup/restore"), File(root, "databases/locus.db"), File(root, "files/datastore/settings.json"),
            File(root, "files/agent-home"), File(root, "files/workspace"), File(root, "files/datastore/secrets.enc"), fs = failing,
        )
        repeat(2) {
            val r = restore()
            File(r.staged, "agent-home/connectors").mkdirs()
            File(r.staged, "agent-home/connectors/z.json").writeText("""{"id":"z","kind":"mcp","name":"Zap","description":"d","baseUrl":"https://x/s/REMOVED"}""")
            r.noteMissingConnectors()
            r.markReady()
            assertTrue(r.apply())
            assertFalse(r.root.exists(), "the stage is cleaned up")
            assertFalse(r.swapInProgress(), "a new restore can be staged")
        }
    }
}
