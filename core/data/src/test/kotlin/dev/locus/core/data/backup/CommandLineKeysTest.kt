package dev.locus.core.data.backup

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * A local MCP server's command line in a backup without keys (#827, #833): each form of #827's table goes whole, quotes
 * and all, and what isn't a key stays byte for byte. Every key here is made up; ones in a vendor's format are built by
 * concatenation so secret scanners stay quiet.
 */
class CommandLineKeysTest {
    private val k = "a8f3k2m9x1"
    private val brave = "BSAq7dK2mZx9Lw4TnV8cRy3H"
    private val botId = "123456789"
    private val botToken = "AAH" + "x7Kp2mQ9vL4nR8tW3yZ6bC1dF5gJ0hSe"
    private val sk = "sk-" + "madeUpKey0123456789abcdef"
    private val ghp = "ghp_" + "madeUpToken0123456789ABCDEFabcdef"
    private val slack = "xox" + "b-1234567890-madeupvalue"

    /** [input] cleaned is [expected], and none of [secrets], nor any word of one, is left in it. */
    private fun line(input: String, expected: String, vararg secrets: String) {
        val out = CommandLineSecrets.line(input)
        assertEquals(expected, out, input)
        secrets.flatMap(::parts).forEach { assertFalse(it in out, "$it left in $out") }
        assertEquals(expected, CommandLineSecrets.line(expected), "cleaning again changes nothing")
    }

    private fun args(input: List<String>, expected: List<String>, vararg secrets: String) {
        val out = CommandLineSecrets.args(input)
        assertEquals(expected, out, input.toString())
        secrets.flatMap(::parts).forEach { part -> assertFalse(out.any { part in it }, "$part left in $out") }
    }

    private fun parts(secret: String) = listOf(secret) + secret.split(' ', ':', '=').filter { it.length >= 4 }

    @Test
    fun `every form in the issue's table is left out whole, on the command line`() {
        line("npx srv --header=\"Authorization: Bearer $k\"", "npx srv --header=\"Authorization: Bearer REMOVED\"", k)
        line("node s.js --config '{\"apiKey\": \"$brave\"}'", "node s.js --config '{\"apiKey\":\"REMOVED\"}'", brave)
        line("node bot.js https://api.telegram.org/bot$botId:$botToken/", "node bot.js https://api.telegram.org/REMOVED/", botToken)
        line("mysql -p hunter2 db", "mysql -p REMOVED db", "hunter2")
        line("srv --token=\"Bearer $k\"", "srv --token=\"Bearer REMOVED\"", k)
        line("AUTHORIZATION=Bearer $k srv", "AUTHORIZATION=Bearer REMOVED srv", k)
        line("srv --password \"correct horse battery\"", "srv --password REMOVED", "correct horse battery")
        line("DB_PASSWORD='blue river stone' srv", "DB_PASSWORD=REMOVED srv", "blue river stone")
    }

    @Test
    fun `every form in the issue's table is left out whole, as arguments`() {
        args(listOf("--header=Authorization: Bearer $k"), listOf("--header=Authorization: Bearer REMOVED"), k)
        args(listOf("--header=\"Authorization: Bearer $k\""), listOf("--header=\"Authorization: Bearer REMOVED\""), k)
        args(listOf("--config", "{\"apiKey\": \"$brave\"}"), listOf("--config", "{\"apiKey\":\"REMOVED\"}"), brave)
        args(listOf("https://api.telegram.org/bot$botId:$botToken/"), listOf("https://api.telegram.org/REMOVED/"), botToken)
        args(listOf("-p", "hunter2"), listOf("-p", "REMOVED"), "hunter2")
        args(listOf("--token=\"Bearer $k\""), listOf("--token=\"Bearer REMOVED\""), k)
        args(listOf("AUTHORIZATION=Bearer $k"), listOf("AUTHORIZATION=Bearer REMOVED"), k)
        args(listOf("--password", "correct horse battery"), listOf("--password", "REMOVED"), "correct horse battery")
        args(listOf("DB_PASSWORD='blue river stone'"), listOf("DB_PASSWORD='REMOVED'"), "blue river stone")
    }

    @Test
    fun `quoted values, two-word schemes, header names and env options lose their keys`() {
        line("srv --password=\"correct horse battery\"", "srv --password=REMOVED", "correct horse battery")
        line("AUTHORIZATION='Bearer $k' srv", "AUTHORIZATION='Bearer REMOVED' srv", k)
        line("curl -H \"Authorization: Token token=$k\"", "curl -H \"Authorization: Token REMOVED\"", k)
        line("curl -H \"Authorization: MediaBrowser Token=\\\"$k\\\"\"", "curl -H \"Authorization: REMOVED\"", k)
        line(
            "curl -H \"X-Api-Key: $k\" -H \"Cookie: sid=$k\" -H \"Proxy-Authorization: Basic dXNlcjpodW50ZXIy\"",
            "curl -H \"X-Api-Key: REMOVED\" -H \"Cookie: REMOVED\" -H \"Proxy-Authorization: Basic REMOVED\"",
            k, "dXNlcjpodW50ZXIy",
        )
        line("curl -H\"Authorization: Bearer $k\" https://x.example", "curl -H\"Authorization: Bearer REMOVED\" https://x.example", k)
        line("srv --header=Authorization:Bearer\\ $k", "srv --header='Authorization:Bearer REMOVED'", k)
        line("docker run --env API_KEY=$k -e GITHUB_TOKEN=$ghp img", "docker run --env API_KEY=REMOVED -e GITHUB_TOKEN=REMOVED img", k, ghp)
        line("docker run --env=API_KEY=$k img", "docker run --env=API_KEY=REMOVED img", k)
        line("node s.js --config \"{\\\"apiKey\\\": \\\"$brave\\\"}\"", "node s.js --config \"{\\\"apiKey\\\":\\\"REMOVED\\\"}\"", brave)
        args(listOf("-e", "API_KEY=$k"), listOf("-e", "API_KEY=REMOVED"), k)
    }

    @Test
    fun `one-letter flags - p's value goes, u's password goes, k takes none`() {
        line("mysql -phunter2 db", "mysql -pREMOVED db", "hunter2")
        line("mysql -p=hunter2 db", "mysql -p=REMOVED db", "hunter2")
        line("srv -port 8080", "srv -port 8080")
        line("curl -u alice:hunter2 https://x.example", "curl -u alice:REMOVED https://x.example", "hunter2")
        line("curl --user=alice:hunter2 https://x.example", "curl --user=alice:REMOVED https://x.example", "hunter2")
        line("curl -ualice:hunter2 https://x.example", "curl -ualice:REMOVED https://x.example", "hunter2")
        line("curl -k -u alice https://x.example/mcp", "curl -k -u alice https://x.example/mcp")
    }

    @Test
    fun `an address whose password holds a slash goes whole, an at sign in a path stays`() {
        line("srv postgresql://admin:pa/ss9@db.internal/prod", "srv postgresql://REMOVED", "pa/ss9", "ss9")
        for (kept in listOf("srv https://social.example/@user", "srv http://localhost:8080/@scope/pkg", "srv http://[::1]:3000/@x")) line(kept, kept)
    }

    @Test
    fun `a key that starts with a dash goes, the next flag stays`() {
        line("srv --password -S3cret9 --verbose", "srv --password REMOVED --verbose", "S3cret9")
        for (kept in listOf("srv --token --verbose", "srv --token -y pkg", "srv --token --port=8080")) line(kept, kept)
    }

    @Test
    fun `a short random word goes wherever it stands`() {
        line("srv -t $k start", "srv -t REMOVED start", k)
        line("srv $k", "srv REMOVED", k)
        for (kept in listOf("python3 srv", "srv utf8mb4 h264", "srv gpt4o v1beta1")) line(kept, kept)
    }

    @Test
    fun `nested command lines are read the same way`() {
        line("sh -c 'npx srv --api-key $k'", "sh -c 'npx srv --api-key REMOVED'", k)
        line("bash -lc \"API_KEY=$k npx srv\"", "bash -lc \"API_KEY=REMOVED npx srv\"", k)
        args(listOf("npx srv --token $k"), listOf("npx srv --token REMOVED"), k)
        assertEquals("sh -c" to listOf("npx srv --token REMOVED"), CommandLineSecrets.local("sh -c", listOf("npx srv --token $k")))
        // A flag at the end of the command takes its value from the first argument, as the server is started.
        assertEquals("npx srv --api-key" to listOf("REMOVED"), CommandLineSecrets.local("npx srv --api-key", listOf(k)))
    }

    @Test
    fun `addresses lose keys in the path, the fragment, encoded names, nested addresses and known formats`() {
        line("srv https://x.example/mcp?api%5Fkey=$k", "srv https://x.example/mcp?api%5Fkey=REMOVED", k)
        line("srv 'https://x.example/cb#access_token=$k&state=ok'", "srv 'https://x.example/cb#access_token=REMOVED&state=ok'", k)
        line("srv https://x.example/cb#access_token=$k", "srv https://x.example/cb#access_token=REMOVED", k)
        line(
            "srv \"https://x.example/go?next=https%3A%2F%2Fme%3Ahunter2%40y.example%2F\"",
            "srv \"https://x.example/go?next=REMOVED\"",
            "hunter2",
        )
        line("srv https://x.example/mcp?ref=$slack", "srv https://x.example/mcp?ref=REMOVED", slack)
        assertEquals("https://api.telegram.org/REMOVED/sendMessage", ConnectorAddresses.scrub("https://api.telegram.org/bot$botId:$botToken/sendMessage"))
    }

    @Test
    fun `SecretScrubber's finds go too, inside one word and across words`() {
        line("srv $sk", "srv REMOVED", sk)
        line("srv client_secret = ${k}x", "srv client_secret = REMOVED", k)
        args(listOf("--note", "use $slack here"), listOf("--note", "use REMOVED here"), slack)
    }

    @Test
    fun `a JSON argument keeps what's harmless and loses keys, headers and nested command lines`() {
        val config = """{"mcpServers":{"b":{"command":"npx","args":["-y","srv","--api-key","$k"],"env":{"BRAVE_API_KEY":"$brave"},""" +
            """"url":"https://u:hunter2@x.example/mcp","headers":{"Authorization":"Bearer $k","Accept":"text/plain"},"timeout":30}}}"""
        val out = CommandLineSecrets.args(listOf("--config", config))
        listOf(k, brave, "hunter2").forEach { assertFalse(it in out[1], "$it left in $out") }
        listOf("\"-y\"", "\"srv\"", "\"--api-key\"", "\"Accept\":\"text/plain\"", "\"timeout\":30", "https://x.example/mcp").forEach {
            assertTrue(it in out[1], "$it not in $out")
        }
        args(listOf("--list", "[\"Authorization: Bearer $k\", \"plain\"]"), listOf("--list", "[\"Authorization: Bearer REMOVED\",\"plain\"]"), k)
    }

    /** #866: a connector that loses any of these doesn't start after a restore. */
    @Test
    fun `a double dash, a pass flag that is a verb, and long lower-case names stay`() {
        listOf(
            "uvx mcp-proxy --pass-environment -- uvx srv",
            "uvx mcp-proxy --pass-through -- uvx srv --port 8080",
            "npx -y mcp-server-sequential-thinking-tools-v2",
            "npx -y @acme/mcp-server-sequential-thinking-tools-v2",
            "npx mcp-remote https://gitmcp.io/owner/a-repository-with-a-really-long-name-indeed",
            "srv --db-pass -- run",
        ).forEach { line(it, it) }
        val proxy = listOf("mcp-proxy", "--pass-environment", "--", "uvx", "srv")
        args(proxy, proxy)
    }

    @Test
    fun `next to those, keys still go`() {
        line("srv --db-pass hunter2 -- run", "srv --db-pass REMOVED -- run", "hunter2")
        line("srv --pass hunter2", "srv --pass REMOVED", "hunter2")
        line("srv --pass-environment $sk", "srv --pass-environment REMOVED", sk)
        line("uvx mcp-proxy --pass-environment -- srv --token $k", "uvx mcp-proxy --pass-environment -- srv --token REMOVED", k)
        // Dashes don't make a name of random letters, hex, or letters mixed with digits.
        listOf(
            "xkqvz-wrtpl-mnbvc-zxcvb-qwrtp-lkjhg-2", "3f9a1c-77be02-d41d8c-d98f00-b204e9-800998", "a8f3k2-m9x1p7-q4w8e2-r5t6y7-u3i9o1",
        ).forEach { key ->
            line("srv $key", "srv REMOVED", key)
            line("npx mcp-remote https://mcp.example/s/$key/mcp", "npx mcp-remote https://mcp.example/s/REMOVED/mcp", key)
        }
    }

    @Test
    fun `what isn't a key stays byte for byte`() {
        listOf(
            "npx -y @acme/mcp-server --max-tokens 4096 --tokenizer cl100k --api-key-file /run/k --auth none --session stdio",
            "uvx srv --api-key-env BRAVE_KEY --token-path /run/token --secret-name prod-key --profile-name work --token-url https://auth.example/oauth/token --port 8080",
            "node server.js --model gpt-4o --temperature 0.2 --output-dir ./out /workspace/data",
            "npx srv --api-key \$API_KEY --token \${TOKEN} -H \"Authorization: Bearer \$TOKEN\"",
            "sh -c 'cd /workspace && npx srv --verbose'  # starts the server",
            "srv -port 8080 -e DEBUG=1 --auth oauth --code false --key none --exit-code 0 --country-code US",
            "srv \"a b\" 'c d' e\\ f \"\" ''   --env-file .env --name \"My Server\"",
            "[ -f /run/k ] && srv --token \$(cat /run/secrets/token) || echo \"no key file\" > /tmp/log 2>&1",
        ).forEach { line(it, it) }
        val harmless = listOf("--max-tokens", "4096", "--tokenizer", "cl100k", "--api-key-file", "/run/k", "--auth", "none", "--session", "stdio", "--port", "8080", "@scope/pkg", "/workspace")
        args(harmless, harmless)
    }

    @Test
    fun `a number or a placeholder's default under a credential's name is still a key`() {
        line("srv --password 12345678 --pin 1234 --token 123456", "srv --password REMOVED --pin REMOVED --token REMOVED", "12345678", "123456")
        line("srv --auth s3cr3tv4lue --session abc123 --code 4711 --key xyz", "srv --auth REMOVED --session REMOVED --code REMOVED --key REMOVED", "s3cr3tv4lue", "abc123", "4711")
        line("srv --token \${TOKEN:-t0k3nv4lue}", "srv --token \${TOKEN:-REMOVED}", "t0k3nv4lue")
        line("API_KEY=\${API_KEY:-$k} srv", "API_KEY=\${API_KEY:-REMOVED} srv", k)
        line("srv --token \$(echo hunter2)", "srv --token REMOVED", "hunter2")
    }

    @Test
    fun `what can't be read is left out from where it starts`() {
        line("srv --name 'abc def", "srv --name REMOVED", "abc def")
        line("srv --flag \"$k rest", "srv --flag REMOVED", k)
        line("srv --x=ab'c d", "srv --x=abREMOVED")
        line("srv --token \$(cat 'oops)", "srv --token REMOVED", "oops")
        line("srv --config '{apiKey: \"$k\"}'", "srv --config REMOVED", k)
        line("srv --token '{\"a\": \"$k\"}'", "srv --token REMOVED", k)
        line("srv \"", "srv REMOVED")
        line("srv \$(", "srv REMOVED")
        line("srv `x", "srv REMOVED")
        line("srv \${X", "srv REMOVED")
        line("srv a\$(echo 'b)", "srv aREMOVED")
        // Odd lines don't throw, and cleaning what was cleaned changes nothing.
        listOf("", "   ", "\\", "a\\", "--", "-", "=", ":", "a=", "-p", "-H", "-u", "sh -c", "{", "[", "#", "x # y 'z", "\$'a\\'b'", "a;;b||c")
            .forEach { val once = CommandLineSecrets.line(it); assertEquals(once, CommandLineSecrets.line(once), it) }
    }

    private fun assertTrue(value: Boolean, message: String) = kotlin.test.assertTrue(value, message)
}
