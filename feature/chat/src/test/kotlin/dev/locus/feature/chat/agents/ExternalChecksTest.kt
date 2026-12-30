package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolContent
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.model.CheckState
import dev.locus.core.model.checkEnds
import org.junit.Test
import kotlin.test.assertEquals

/** What a coding agent's steps say about its tests: a refused, stopped or differently placed run is never told as another. */
class ExternalChecksTest {
    private var id = 0

    private fun call(command: String, status: AcpToolStatus, vararg output: String) =
        AcpToolCall("k${id++}", "`$command`", AcpToolKind.EXECUTE, status, output.map { AcpToolContent.Text(it) }, input = """{"command":"$command"}""")

    private fun passed(command: String = "npm test") = call(command, AcpToolStatus.COMPLETED, "Tests:       44 passed, 44 total")
    private fun failed(command: String = "npm test") = call(command, AcpToolStatus.FAILED, "Tests:       2 failed, 42 passed, 44 total")
    private fun state(vararg calls: AcpToolCall): CheckState? = checkEnds(agentChecks(calls.toList())).singleOrNull()?.state

    @Test
    fun `a refused or stopped command isn't a failed test`() {
        assertEquals(null, state(call("npm test", AcpToolStatus.FAILED, "The user doesn't want to run this command.")))
        val stopped = ExternalTranscript(items = listOf(ExternalItem.Tool("c", call("npm test", AcpToolStatus.IN_PROGRESS)))).settle()
        assertEquals(null, state(*stopped.items.filterIsInstance<ExternalItem.Tool>().map { it.call }.toTypedArray()))
    }

    @Test
    fun `an exit code or the runner's own words say that tests failed`() {
        assertEquals(CheckState.FAILED, state(failed()))
        assertEquals(CheckState.FAILED, state(call("npm test", AcpToolStatus.FAILED, "Exit code 1\nsomething broke")))
        assertEquals(CheckState.FAILED, state(call("npm run build", AcpToolStatus.FAILED, "```\nExit code 2\nsrc/a.ts: error\n```")))
    }

    @Test
    fun `after a pass, a run nothing is known of leaves the tests unclear, and after a failure they stay failed`() {
        val unknown = call("npm test", AcpToolStatus.FAILED, "Something went wrong")
        assertEquals(CheckState.UNCLEAR, state(passed(), unknown))
        assertEquals(CheckState.FAILED, state(failed(), unknown))
        assertEquals(CheckState.PASSED, state(unknown, passed()))
    }

    @Test
    fun `a pass in one folder doesn't clear a failure in another`() {
        assertEquals(CheckState.UNCLEAR, state(failed("cd web && npm test"), passed("cd api && npm test")))
        assertEquals(CheckState.PASSED, state(failed("cd web && npm test"), passed("cd web && npm test")))
        // A shell that stays open keeps the folder of a cd on its own.
        assertEquals(CheckState.UNCLEAR, state(call("cd web", AcpToolStatus.COMPLETED), failed(), call("cd ../api", AcpToolStatus.COMPLETED), passed()))
    }
}
