package dev.locus.core.agent

import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.StopReason
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Replies the model didn't finish (#523, #524): cut off by the output limit, or paused by the provider. None of them
 * is a finished task, and none of them may repeat without end.
 */
class OutputLimitLoopTest {
    private val conversation = Conversation("c", "t", "p", "system", 0, 0)
    private val user = Message("u", "c", Role.USER, listOf(Part.Text("Write the report")), 0)

    /** Plays [turns] in order, keeping each request; past the end it repeats the last one. */
    private class Scripted(private val turns: List<AssistantTurn>) : ChatModel {
        val requests = mutableListOf<ChatRequest>()
        override val format = ApiFormat.ANTHROPIC_MESSAGES
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
            requests += request
            emit(ChatEvent.Completed(turns[minOf(requests.size - 1, turns.lastIndex)]))
        }
    }

    private class Store : TranscriptStore {
        val messages = mutableListOf<Message>()
        override suspend fun append(message: Message) { messages += message }
        override suspend fun record(entry: AuditEntry) = Unit
    }

    private class Probe(name: String) : Tool {
        var runs = 0
        override val risk = ToolRisk.READ
        override val spec = ToolSpec(name, "probe", ObjectSchema().string("path", "p", required = false).build())
        override fun describe(args: JsonObject) = "probe"
        override suspend fun isObservation(args: JsonObject) = false
        override suspend fun execute(args: JsonObject): ToolResult = ToolResult("ran").also { runs++ }
    }

    private fun text(text: String, stop: StopReason) = AssistantTurn(text, emptyList(), stop, ApiFormat.ANTHROPIC_MESSAGES, null)

    private var callIds = 0
    private fun cutCall() = AssistantTurn(
        "", listOf(Part.ToolCall("k${callIds++}", "write_file", """{"path":"big.txt"""")), StopReason.MAX_TOKENS, ApiFormat.ANTHROPIC_MESSAGES, null,
    )

    private suspend fun run(model: Scripted, vararg tools: Tool, config: AgentConfig = AgentConfig()): Pair<Outcome, Store> {
        val store = Store()
        var n = 0
        val events = AgentLoop(model, ToolRegistry(tools.toList()), { ToolPolicy.ALLOW }, { true }, store, config, ids = { "id${n++}" })
            .run(conversation, listOf(user)).toList()
        return (events.last() as AgentEvent.Finished).outcome to store
    }

    @Test
    fun `steps whose call keeps hitting the output limit stop after three in a row`() = runTest {
        val write = Probe("write_file")
        val model = Scripted(listOf(cutCall(), cutCall(), cutCall(), cutCall(), cutCall(), cutCall()))
        val (outcome, store) = run(model, write)
        val loop = assertIs<Outcome.ToolLoopStopped>(outcome).loop
        assertEquals(ToolLoop.Kind.OUTPUT_LIMIT, loop.kind)
        assertEquals(ToolLoopGuard.OUTPUT_LIMIT_STEPS, model.requests.size)
        assertEquals(0, write.runs)
        // Every cut-off call has its result, so the chat can go on from here.
        assertEquals(ToolLoopGuard.OUTPUT_LIMIT_STEPS, store.messages.count { it.role == Role.TOOL })
        assertTrue("output limit" in loop.message, loop.message)
    }

    @Test
    fun `a step that gets through ends the output-limit streak`() = runTest {
        val write = Probe("write_file")
        val ok = AssistantTurn("", listOf(Part.ToolCall("ok", "write_file", """{"path":"a.txt"}""")), StopReason.TOOL_USE, ApiFormat.ANTHROPIC_MESSAGES, null)
        val model = Scripted(listOf(cutCall(), cutCall(), ok, cutCall(), cutCall(), text("Done.", StopReason.END_TURN)))
        val (outcome, _) = run(model, write)
        assertEquals(Outcome.Completed, outcome)
        assertEquals(1, write.runs)
    }

    @Test
    fun `an answer cut off by the output limit is continued, not reported as finished`() = runTest {
        val model = Scripted(listOf(text("The first half of the rep", StopReason.MAX_TOKENS), text("ort, and the rest.", StopReason.END_TURN)))
        val (outcome, store) = run(model)
        assertEquals(Outcome.Completed, outcome)
        assertEquals(2, model.requests.size)
        // The second request carries the cut-off text and Locus's note asking to go on from where it stopped.
        val second = model.requests[1].messages
        assertEquals("The first half of the rep", second[second.size - 2].text)
        assertTrue(ModeNote.isAgentNote(second.last()), second.last().toString())
        assertTrue("cut off" in second.last().text, second.last().text)
        assertEquals(listOf("The first half of the rep", "ort, and the rest."), store.messages.filter { it.role == Role.ASSISTANT }.map { it.text })
    }

    @Test
    fun `an answer still cut off after the continues ends as cut off`() = runTest {
        val model = Scripted(listOf(text("and on", StopReason.MAX_TOKENS)))
        val (outcome, _) = run(model)
        val cut = assertIs<Outcome.CutOff>(outcome)
        assertEquals(false, cut.paused)
        assertEquals(OutputLimit.CONTINUES + 1, model.requests.size)
    }

    @Test
    fun `an on-device reply stopped for heat or its length cap isn't continued`() = runTest {
        // On-device engines report MAX_TOKENS when decoding stopped for critical heat or at Light mode's cap: asking
        // the model to go on would start it again on a hot phone, or undo the cap. The reply ends as it did before.
        val hot = AssistantTurn(
            "Half an answer\n\n[Stopped early: the phone reached a critical temperature.]", emptyList(), StopReason.MAX_TOKENS, ApiFormat.ON_DEVICE, null,
        )
        val model = Scripted(listOf(hot, text("must not be asked", StopReason.END_TURN)))
        val (outcome, store) = run(model)
        assertEquals(Outcome.Completed, outcome)
        assertEquals(1, model.requests.size)
        assertEquals(0, store.messages.count { it.role == Role.USER })
    }

    @Test
    fun `a paused turn is sent back as it is, with nothing after it, and goes on`() = runTest {
        val model = Scripted(listOf(text("Searching the tools", StopReason.PAUSE_TURN), text("Found it.", StopReason.END_TURN)))
        val (outcome, store) = run(model)
        assertEquals(Outcome.Completed, outcome)
        assertEquals(2, model.requests.size)
        // Anthropic: the paused content goes back unchanged as the last message, and no user message follows it.
        val again = model.requests[1].messages.last()
        assertEquals(Role.ASSISTANT, again.role)
        assertEquals("Searching the tools", again.text)
        assertEquals(0, store.messages.count { it.role == Role.USER })
    }

    @Test
    fun `a turn that keeps pausing ends as cut off after a few rounds`() = runTest {
        val model = Scripted(listOf(text("still searching", StopReason.PAUSE_TURN)))
        val (outcome, _) = run(model)
        assertTrue(assertIs<Outcome.CutOff>(outcome).paused)
        assertEquals(OutputLimit.PAUSE_ROUNDS + 1, model.requests.size)
    }

    @Test
    fun `the same failing build counts as the same failure though its time and saved file differ`() {
        val guard = ToolLoopGuard()
        val build = Part.ToolCall("b", "run_command", """{"command":"./gradlew test"}""")
        val stops = (1..ToolLoopGuard.REPEATED_FAILURES).map { n ->
            val saved = ".locus/out/20261217-1200${n}0-${n}ab-run_command.log"
            val output = "> Task :test FAILED\n" + "x".repeat(200) + "\n" + LongOutput.note(1_234 + n, saved)
            val result = Part.ToolResult("b", "run_command", "Exit code 1 (${n}2.${n} s).\nFull output saved to $saved\n$output", isError = true)
            guard.afterStep(listOf(build), listOf(result))
        }
        assertEquals(null, stops.dropLast(1).firstOrNull { it != null })
        assertEquals(ToolLoop.Kind.REPEATED, stops.last()?.kind)
    }
}
