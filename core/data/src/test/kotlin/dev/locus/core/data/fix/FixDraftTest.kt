package dev.locus.core.data.fix

import dev.locus.core.agent.SecretScrubber
import dev.locus.core.model.FixRequest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The "Fix with …" draft (docs/design/fix-with-agent.md): what goes in, what's cut, and that no secret survives. */
class FixDraftTest {
    private val none: (String) -> String = { it }

    private fun request(log: String = "", command: String? = null, exit: Int? = null) =
        FixRequest(FixRequest.Kind.AGENT_INSTALL, "Couldn't install Codex", command = command, exitCode = exit, log = log)

    @Test
    fun `the draft says what failed, the command, the exit code, the output, the environment and the ask`() {
        val draft = FixDraft.build(
            request("npm ERR! code ENOTFOUND\nnpm ERR! network", "npm install -g @openai/codex", 1),
            FixDraft.Env(alpine = "3.24.3", arch = "aarch64", android = "15", locus = "0.2.3", agentPackages = listOf("@openai/codex@0.70.0")),
            none,
        )
        assertTrue(draft.startsWith("Something failed in Locus's Linux on my phone."))
        assertTrue("What failed: Couldn't install Codex" in draft)
        assertTrue("Command: `npm install -g @openai/codex`" in draft)
        assertTrue("Exit code: 1" in draft)
        assertTrue("```text\nnpm ERR! code ENOTFOUND\nnpm ERR! network\n```" in draft)
        assertTrue("- Alpine Linux 3.24.3 (aarch64, proot)" in draft)
        assertTrue("- Android 15" in draft)
        assertTrue("- Locus 0.2.3" in draft)
        assertTrue("- Installing: @openai/codex@0.70.0" in draft)
        assertTrue(draft.endsWith(FixDraft.Words().ask))
    }

    @Test
    fun `missing parts are left out, and no output says so`() {
        val draft = FixDraft.build(FixRequest(FixRequest.Kind.LINUX_SETUP, "Linux couldn't be installed"), FixDraft.Env(), none)
        assertFalse("Command" in draft)
        assertFalse("Exit code" in draft)
        assertFalse("Environment" in draft)
        assertTrue("Last lines of output: It printed nothing." in draft)
    }

    @Test
    fun `the words come in the app's language`() {
        val words = FixDraft.Words(intro = "Algo falló.", what = "Qué falló", output = "Salida", ask = "Arréglalo.")
        val draft = FixDraft.build(request("boom"), FixDraft.Env(), none, words)
        assertTrue(draft.startsWith("Algo falló."))
        assertTrue("Qué falló: Couldn't install Codex" in draft)
        assertTrue("Salida:" in draft)
        assertTrue(draft.endsWith("Arréglalo."))
    }

    @Test
    fun `only the end of a long log is kept, cut at a line, with an ellipsis first`() {
        val log = (1..500).joinToString("\n") { "line $it" }
        val tail = FixDraft.tail(log)
        val lines = tail.lines()
        assertEquals("…", lines.first())
        assertEquals("line 500", lines.last())
        assertEquals(FixDraft.MAX_LINES, lines.size - 1)
        assertEquals("line ${500 - FixDraft.MAX_LINES + 1}", lines[1])
    }

    @Test
    fun `long lines are kept within the character limit`() {
        val log = (1..30).joinToString("\n") { "x".repeat(400) + it }
        val tail = FixDraft.tail(log)
        assertTrue(tail.length <= FixDraft.MAX_CHARS + 2)
        assertTrue(tail.startsWith("…\n"))
        assertTrue(tail.endsWith("x30"))
        // Whole lines: every kept line is a full one.
        tail.lines().drop(1).forEach { assertTrue(Regex("x{400}\\d+").matches(it), it.take(20)) }
    }

    @Test
    fun `one line longer than the limit keeps its end`() {
        val tail = FixDraft.tail("a".repeat(FixDraft.MAX_CHARS * 2) + "END")
        assertTrue(tail.startsWith("…\n"))
        assertTrue(tail.endsWith("END"))
        assertTrue(tail.length <= FixDraft.MAX_CHARS + 2)
    }

    @Test
    fun `colours, progress rewrites and blank edges are cleaned up`() {
        val log = "\n\n\u001B[31merror\u001B[0m: failed   \r\nfetch 10%\rfetch 50%\rfetch 100%\n\n"
        assertEquals("error: failed\nfetch 100%", FixDraft.tail(log))
        assertEquals("", FixDraft.tail(" \n\n"))
    }

    @Test
    fun `a log full of backticks can't close the block early`() {
        val draft = FixDraft.build(request("before\n```\nafter"), FixDraft.Env(), none)
        assertTrue("````text\nbefore\n```\nafter\n````" in draft)
    }

    @Test
    fun `a multi-line command goes in its own block and a long one is cut`() {
        val multi = FixDraft.build(request(command = "set -e\napk add nodejs"), FixDraft.Env(), none)
        assertTrue("Command:\n```sh\nset -e\napk add nodejs\n```" in multi)
        val long = FixDraft.build(request(command = (1..200).joinToString("\n") { "echo step $it" }), FixDraft.Env(), none)
        assertTrue("echo step 1\n" in long)
        assertFalse("echo step 200" in long)
    }

    @Test
    fun `tokens and keys in the log, the command and the title are redacted`() {
        val scrubber = SecretScrubber()
        val key = "sk-" + "a1B2c3D4e5F6g7H8i9J0k1L2"
        val github = "ghp_" + "abcdefghijklmnopqrstuvwxyz0123"
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcdefghijklmnop"
        val draft = FixDraft.build(
            FixRequest(
                FixRequest.Kind.MCP_SERVER,
                "server with $github",
                command = "curl -H 'Authorization: Bearer $jwt' https://x",
                log = "OPENAI_API_KEY=$key\nfailed with token $github",
            ),
            FixDraft.Env(),
            scrubber::scrub,
        )
        listOf(key, github, jwt).forEach { assertFalse(it in draft, "$it leaked") }
        assertTrue(SecretScrubber.SECRET in draft)
    }

    @Test
    fun `a vault value is redacted even where the cut would have split it`() {
        val vault = "my-own-vault-value-0123456789"
        val scrubber = SecretScrubber(listOf(vault))
        // The value straddles the start of what the cut keeps: scrubbing first means no half of it survives.
        val filler = "y".repeat(FixDraft.MAX_CHARS - 15)
        val log = "start $vault$filler"
        val draft = FixDraft.build(request(log), FixDraft.Env(), scrubber::scrub)
        assertFalse(vault in draft)
        assertFalse(vault.takeLast(10) in draft)
        assertFalse("0123456789" in draft)
    }

    @Test
    fun `agent packages are scrubbed too`() {
        val draft = FixDraft.build(request(), FixDraft.Env(agentPackages = listOf("pkg@1.0.0")), { it.replace("pkg", "[x]") })
        assertTrue("Installing: [x]@1.0.0" in draft)
    }

    @Test
    fun `a token in colour is cleaned before it is scrubbed, so it can't hide behind an escape`() {
        val key = "sk-" + "proj0123456789abcdefABCDEF"
        val github = "ghp_" + "abcdefghijklmnopqrstuvwxyz0123"
        val log = "key: \u001B[32m$key\u001B[0m\nAuthorization: Bearer \u001B[1m${github}\u001B[0m"
        val draft = FixDraft.build(request(log), FixDraft.Env(), SecretScrubber()::scrub)
        assertFalse(key in draft)
        assertFalse(github in draft)
        assertFalse("\u001B" in draft)
    }

    @Test
    fun `values after credential-named flags are masked, words in prose are not`() {
        assertEquals("run --api-key [secret] --port 8080", FixDraft.maskFlags("run --api-key 0123abcd --port 8080"))
        assertEquals("x --token='[secret]'", FixDraft.maskFlags("x --token='abcdefg'"))
        assertEquals("GH_TOKEN=[secret] npm i", FixDraft.maskFlags("GH_TOKEN=gho_xyzw npm i"))
        assertEquals("db_password = [secret]", FixDraft.maskFlags("db_password = hunter22"))
        assertEquals("Error: invalid token provided", FixDraft.maskFlags("Error: invalid token provided"))
        assertEquals("--port 8080 --verbose", FixDraft.maskFlags("--port 8080 --verbose"))
        val draft = FixDraft.build(request(command = "server --auth-token abcd1234efgh"), FixDraft.Env(), none)
        assertFalse("abcd1234efgh" in draft)
    }

    @Test
    fun `output left out on purpose says why`() {
        val draft = FixDraft.build(request("secret stuff"), FixDraft.Env(), none, withheld = true)
        assertFalse("secret stuff" in draft)
        assertTrue(FixDraft.Words().withheld in draft)
    }
}
