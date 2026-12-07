package dev.locus.core.data.acp

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The small parts: line framing, the install scripts and the SSH command line. */
class AcpPiecesTest {
    @Test
    fun `lines are split on newline, CRLF is trimmed, an overlong line is dropped`() {
        val lines = mutableListOf<String>()
        val a = LineAssembler(maxBytes = 8)
        a.feed("ab\r\ncd".toByteArray()) { lines += it }
        a.feed("e\n0123456789\nok\nlast".toByteArray()) { lines += it }
        a.finish { lines += it }
        assertEquals(listOf("ab", "cde", "ok", "last"), lines)
        assertEquals(1, a.dropped)
    }

    @Test
    fun `a multibyte character split across reads stays whole`() {
        val bytes = "é\n".toByteArray()
        val lines = mutableListOf<String>()
        val a = LineAssembler()
        a.feed(bytes, 0, 1) { lines += it }
        a.feed(bytes, 1, bytes.size - 1) { lines += it }
        assertEquals(listOf("é"), lines)
    }

    @Test
    fun `download installs check the registry's checksum and tick off steps`() {
        val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
        val script = claude.installScript()!!
        assertTrue(script.startsWith("set -e"))
        assertTrue("sha256sum -c -" in script)
        assertTrue("31d28fd9803e76c930b81cd6ee5d952e16041489d45a2c1c583b9deab6a00784" in script)
        assertTrue("${ExternalAgentSpec.STEP_MARK}1" in script && "${ExternalAgentSpec.STEP_MARK}2" in script)
        assertTrue(script.trimEnd().endsWith(ExternalAgentSpec.DONE_MARK + "'"))
        assertEquals(null, AgentCatalog.builtIn.first { it.id == "antigravity-acp" }.installScript())
    }

    @Test
    fun `every built-in agent has a source and a command`() {
        AgentCatalog.builtIn.forEach {
            assertTrue(it.source.startsWith("https://"), it.id)
            assertTrue(it.command.isNotBlank() && it.binary.isNotBlank(), it.id)
        }
    }

    @Test
    fun `the SSH command quotes the folder and runs through the login shell`() {
        val line = AgentLauncher.remoteCommand("gemini --acp", "/home/me/it's here")
        assertEquals("exec \"\${SHELL:-/bin/sh}\" -lc 'cd -- '\\''/home/me/it'\\''\\'\\'''\\''s here'\\'' && gemini --acp'", line)
    }
}
