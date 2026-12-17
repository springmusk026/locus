package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.model.FixRequest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A failed coding-agent install's "Fix with …" (docs/design/fix-with-agent.md): the step that failed, its exit code and output. */
class InstallFixTest {
    private val codex = AgentCatalog.builtIn.first { it.id == "codex-acp" }

    @Test
    fun `the failed step's command, the exit code, the output and the agent`() {
        val install = AgentInstall("codex-acp", step = 2, total = 2, log = "npm ERR! 404", result = AgentInstall.Result.FAILED, exitCode = 1)
        val r = installFixRequest(codex, install, "Couldn't install Codex")
        assertEquals(FixRequest.Kind.AGENT_INSTALL, r.kind)
        assertEquals(codex.phoneInstall!![1].command, r.command)
        assertEquals(1, r.exitCode)
        assertEquals("npm ERR! 404", r.log)
        assertEquals("codex-acp", r.agentId)
    }

    @Test
    fun `a step out of range has no command`() {
        val install = AgentInstall("codex-acp", step = 9, total = 2, log = "", result = AgentInstall.Result.FAILED)
        assertNull(installFixRequest(codex, install, "x").command)
        assertNull(installFixRequest(codex, install, "x").exitCode)
    }
}
