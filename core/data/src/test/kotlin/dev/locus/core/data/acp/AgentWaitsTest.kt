package dev.locus.core.data.acp

import dev.locus.core.model.AppSettings
import dev.locus.core.model.CustomAgent
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** When a coding agent's turn only waits for the user, so it doesn't keep the phone awake (docs/design/stay-awake.md). */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentWaitsTest {
    private fun call(id: String, status: AcpToolStatus) = AcpToolCall(id, id, AcpToolKind.EXECUTE, status)
    private fun state(vararg calls: AcpToolCall) =
        ExternalChatState(ExternalPhase.Working(0), ExternalTranscript(calls.map { ExternalItem.Tool(it.id, it) }))

    private fun permission(call: AcpToolCall) = ExternalPermission(1, call, emptyList())
    private fun question(step: String?) = ExternalQuestion(1, AcpElicitation(AcpElicitation.Mode.FORM, "Which?", toolCallId = step))

    @Test
    fun `it waits when it asks and nothing else of it runs`() {
        val asking = call("rm", AcpToolStatus.IN_PROGRESS)
        assertEquals(Waits.NO, state(asking).waits, "a step runs, nothing is asked")
        assertEquals(Waits.YES, state(asking).copy(permissions = listOf(permission(asking))).waits)
        assertEquals(Waits.YES, state(asking, call("before", AcpToolStatus.COMPLETED)).copy(permissions = listOf(permission(asking))).waits)
        assertEquals(Waits.NO, state(asking, call("build", AcpToolStatus.IN_PROGRESS)).copy(permissions = listOf(permission(asking))).waits, "another step runs")
        assertEquals(Waits.NO, state(asking).copy(permissions = listOf(permission(asking)), checking = 1).waits, "Auto checks another request")
    }

    @Test
    fun `a question waits too, whether or not it names its step`() {
        val tool = call("ask", AcpToolStatus.IN_PROGRESS)
        assertEquals(Waits.YES, state().copy(questions = listOf(question(null))).waits)
        assertEquals(Waits.YES, state(tool).copy(questions = listOf(question("ask"))).waits)
        assertEquals(Waits.YES, state(tool).copy(questions = listOf(question(null))).waits, "the running step is the one that asks")
        assertEquals(Waits.NO, state(tool, call("build", AcpToolStatus.IN_PROGRESS)).copy(questions = listOf(question(null))).waits)
        assertEquals(Waits.NO, state().copy(questions = listOf(question(null).copy(opened = true))).waits, "a link that was opened is answered")
    }

    @Test
    fun `a step that was only announced may run`() {
        val asking = call("rm", AcpToolStatus.PENDING)
        val announced = call("build", AcpToolStatus.PENDING)
        assertEquals(Waits.YES, state(asking).copy(permissions = listOf(permission(asking))).waits)
        assertEquals(Waits.MAYBE, state(asking, announced).copy(permissions = listOf(permission(asking))).waits)
        assertEquals(Waits.YES, state(asking, announced).copy(permissions = listOf(permission(asking), permission(announced))).waits, "both ask")
    }

    @Test
    fun `an announced step counts as running for ten minutes, and again after a change`() = runTest {
        val asking = call("rm", AcpToolStatus.PENDING)
        val asks = state(asking, call("build", AcpToolStatus.PENDING)).copy(permissions = listOf(permission(asking)))
        val turn = MutableStateFlow(asks)
        var waits: Boolean? = null
        backgroundScope.launch { turn.onlyWaits().collect { waits = it } }
        advanceTimeBy(ANNOUNCED_MS - 1)
        assertEquals(false, waits)
        advanceTimeBy(2)
        assertEquals(true, waits)
        // It says that it runs: the phone is needed again, however long it takes.
        turn.value = state(asking, call("build", AcpToolStatus.IN_PROGRESS)).copy(permissions = listOf(permission(asking)))
        advanceTimeBy(ANNOUNCED_MS * 3)
        assertEquals(false, waits)
        turn.value = state(asking, call("build", AcpToolStatus.COMPLETED)).copy(permissions = listOf(permission(asking)))
        advanceTimeBy(1)
        assertEquals(true, waits)
    }

    @Test
    fun `Locus's own question about a file is the step's that writes it`() {
        val own = permission(call("locus-write-1", AcpToolStatus.PENDING)).copy(fromLocus = true)
        val edit = call("edit", AcpToolStatus.IN_PROGRESS)
        assertEquals(Waits.YES, state(edit).copy(permissions = listOf(own)).waits)
        assertEquals(Waits.NO, state(edit, call("build", AcpToolStatus.IN_PROGRESS)).copy(permissions = listOf(own)).waits)
    }

    @Test
    fun `its chat stops working while it asks and works again on the answer`() = runTest {
        val agent = CustomAgent("fake-agent", "Fake", "fake-acp")
        val g = TestGraph(backgroundScope, AppSettings(customAgents = listOf(agent)))
        g.externalAgents.launcher = ExternalLauncher { _, _, s: CoroutineScope ->
            FakeAcpAgent(s).also { a ->
                a.on["session/prompt"] = {
                    val params = buildJsonObject {
                        put("sessionId", "s1")
                        put("toolCall", buildJsonObject { put("toolCallId", "t9"); put("title", "rm -rf build"); put("kind", "execute") })
                        put("options", buildJsonArray { add(buildJsonObject { put("optionId", "once"); put("name", "Allow once"); put("kind", "allow_once") }) })
                    }
                    a.call(100, "session/request_permission", params)
                    // Goes on working after the answer.
                    kotlinx.coroutines.awaitCancellation()
                }
            }
        }
        val chat = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        val session = assertNotNull(g.externalAgents.show(chat))
        session.send("Clean up")
        val asked = session.state.first { it.permissions.isNotEmpty() }.permissions.single()
        g.externalRuns.working.first { it.isEmpty() }
        assertEquals(setOf(chat), g.externalRuns.active.value, "the service stays up")
        session.answer(asked.id, "once")
        assertEquals(setOf(chat), g.externalRuns.working.first { it.isNotEmpty() })
    }
}
