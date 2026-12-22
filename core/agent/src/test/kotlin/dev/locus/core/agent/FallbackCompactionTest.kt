package dev.locus.core.agent

import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.LlmFailure
import dev.locus.core.llm.StopReason
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A run that falls back to a backup compacts by the backup's window, not the run's own model's (#765). */
class FallbackCompactionTest {
    private val conversation = Conversation("chat-1", "t", "p", "system", 0, 0)
    private val task = Message("u", "chat-1", Role.USER, listOf(Part.Text("Rename every photo in the trip folder by date")), 0)

    /** Plays [script] in order: a turn, or an exception to throw for that request. */
    private class Scripted(vararg script: Any) : ChatModel {
        val queue = ArrayDeque(script.toList())
        val requests = mutableListOf<ChatRequest>()
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
            requests += request.copy(messages = request.messages.toList())
            when (val next = queue.removeFirst()) {
                is Throwable -> throw next
                is AssistantTurn -> emit(ChatEvent.Completed(next))
                else -> error("bad script")
            }
        }
    }

    private class Touch : Tool {
        override val risk = ToolRisk.WRITE
        override val spec = ToolSpec("touch", "test", ObjectSchema().string("path", "p").build())
        override fun describe(args: JsonObject) = "touch"
        override suspend fun execute(args: JsonObject): ToolResult = ToolResult("renamed")
    }

    private class Store : TranscriptStore {
        val messages = mutableListOf<Message>()
        override suspend fun append(message: Message) { messages += message }
        override suspend fun record(entry: AuditEntry) = Unit
    }

    private fun touch(id: String, usage: Int) = AssistantTurn(
        "", listOf(Part.ToolCall(id, "touch", """{"path":"a.jpg"}""")), StopReason.TOOL_USE, ApiFormat.OPENAI_CHAT, null,
        usage = TokenUsage(usage, 50),
    )

    private val summary = AssistantTurn(
        "Renamed the 2023 photos; the 2024 folder is next. Naming scheme: YYYY-MM-DD_n.jpg.", emptyList(), StopReason.END_TURN, ApiFormat.OPENAI_CHAT, null,
        usage = TokenUsage(900, 40),
    )
    private val done = AssistantTurn("All renamed.", emptyList(), StopReason.END_TURN, ApiFormat.OPENAI_CHAT, null, usage = TokenUsage(200, 10))
    private val quota = LlmException("p: out of credit", 402, kind = LlmFailure.QUOTA)

    private var n = 0

    /** [primary] on a window of [ownWindow]; its one backup, [backup], on [backupWindow]. */
    private fun loop(primary: ChatModel, backup: ChatModel, ownWindow: Int, backupWindow: Int, store: Store) =
        loop(primary, backup, ownWindow, store) { FallbackWindow(CompactionSetup(backupWindow, prompt = "Summarise the chat."), backupWindow) }

    private fun loop(primary: ChatModel, backup: ChatModel, ownWindow: Int, store: Store, window: suspend () -> FallbackWindow) = AgentLoop(
        primary, ToolRegistry(listOf(Touch())), { ToolPolicy.ALLOW }, ApprovalGate { true }, store,
        AgentConfig(
            providerId = "primary", model = "main", modelLabel = "main (Primary)",
            compaction = CompactionSetup(ownWindow, prompt = "Summarise the chat."),
            fallbacks = listOf(
                FallbackModel(
                    "b", "backup", "backup (B)",
                    window = window,
                ) { backup },
            ),
        ),
        ids = { "id${n++}" },
    )

    @Test
    fun `a backup with a smaller window compacts at its own threshold`() = runTest {
        val primary = Scripted(quota)
        // 13,000 tokens: past 80% of the backup's 16,000, far below 80% of the run's own 200,000.
        val backup = Scripted(touch("c1", 13_000), summary, done)
        val store = Store().apply { messages += task }
        val events = loop(primary, backup, ownWindow = 200_000, backupWindow = 16_000, store).run(conversation, listOf(task)).toList()

        assertIs<Outcome.Completed>(events.filterIsInstance<AgentEvent.Finished>().single().outcome)
        assertEquals(16_000, events.filterIsInstance<AgentEvent.FellBack>().single().window, "the meter is told the backup's window")
        assertTrue(events.any { it is AgentEvent.Compacting && !it.overflow }, "compaction triggers at the backup's threshold")
        val compacted = events.filterIsInstance<AgentEvent.Compacted>().single()
        assertEquals("b" to "backup", compacted.providerId to compacted.model, "the backup wrote the summary")
        store.messages.single { m -> m.parts.any { it is Part.Checkpoint } }
        // The step, the summary and the step after it all went to the backup.
        assertEquals(1, primary.requests.size)
        assertEquals(3, backup.requests.size)
        assertEquals("Summarise the chat.", backup.requests[1].messages.last().text)
    }

    @Test
    fun `a backup with a larger window doesn't compact at the run's own threshold`() = runTest {
        val primary = Scripted(quota)
        // 13,000 tokens: past 80% of the run's own 16,000, far below 80% of the backup's 200,000.
        val backup = Scripted(touch("c1", 13_000), done)
        val store = Store().apply { messages += task }
        val events = loop(primary, backup, ownWindow = 16_000, backupWindow = 200_000, store).run(conversation, listOf(task)).toList()

        assertIs<Outcome.Completed>(events.filterIsInstance<AgentEvent.Finished>().single().outcome)
        assertTrue(events.none { it is AgentEvent.Compacting || it is AgentEvent.Compacted }, "no summary on a backup with room left")
        assertEquals(2, backup.requests.size)
    }

    @Test
    fun `a backup whose window can't be read still serves, compacting by the run's own setup`() = runTest {
        val primary = Scripted(quota)
        // 13,000 tokens: past 80% of the run's own 16,000.
        val backup = Scripted(touch("c1", 13_000), summary, done)
        val store = Store().apply { messages += task }
        val events = loop(primary, backup, ownWindow = 16_000, store) { throw IllegalStateException("model list offline") }
            .run(conversation, listOf(task)).toList()

        assertIs<Outcome.Completed>(events.filterIsInstance<AgentEvent.Finished>().single().outcome)
        assertEquals(null, events.filterIsInstance<AgentEvent.FellBack>().single().window)
        assertEquals(1, events.filterIsInstance<AgentEvent.Compacted>().size, "the run's own threshold still applies")
        assertEquals(3, backup.requests.size)
    }

    /** A window nothing knows (#717's rule): no threshold to compact at, as for a chat on such a model. */
    @Test
    fun `a backup whose window is unknown doesn't compact at the run's own threshold`() = runTest {
        val backup = Scripted(touch("c1", 13_000), done)
        val store = Store().apply { messages += task }
        val unknown = FallbackWindow(CompactionSetup(null, prompt = PROMPT), null)
        val events = loop(Scripted(quota), backup, ownWindow = 16_000, store) { unknown }.run(conversation, listOf(task)).toList()

        assertIs<Outcome.Completed>(events.filterIsInstance<AgentEvent.Finished>().single().outcome)
        assertEquals(null, events.filterIsInstance<AgentEvent.FellBack>().single().window)
        assertTrue(events.none { it is AgentEvent.Compacting }, "no threshold to compact at")
    }

    /** Overflowing in the very step the run fell back in uses the backup's setup, not the run's. */
    @Test
    fun `an overflow on the backup is summarised by the backup's own setup`() = runTest {
        val overflow = LlmException("b: prompt is too long: 17000 tokens > 16000 maximum", 400, kind = LlmFailure.CONTEXT_OVERFLOW)
        val backup = Scripted(overflow, summary, done)
        val store = Store().apply { messages += task }
        val window = FallbackWindow(CompactionSetup(16_000, prompt = "Summarise for the backup."), 16_000)
        val events = loop(Scripted(touch("c1", 100), quota), backup, ownWindow = 200_000, store) { window }.run(conversation, listOf(task)).toList()

        assertIs<Outcome.Completed>(events.filterIsInstance<AgentEvent.Finished>().single().outcome)
        assertEquals("Summarise for the backup.", backup.requests[1].messages.last().text)
    }

    /** Answers a summary request (its last message is the prompt) after [delayMs], and the run's own steps from [steps]. */
    private class Early(private val delayMs: Long, private val summary: Any, vararg steps: Any) : ChatModel {
        private val steps = ArrayDeque(steps.toList())
        var summaries = 0
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
            if (request.messages.last().text == PROMPT) {
                summaries++
                delay(delayMs)
                if (summary is Throwable) throw summary
                emit(ChatEvent.Completed(summary as AssistantTurn))
            } else {
                delay(STEP_MS)
                when (val next = steps.removeFirst()) {
                    is Throwable -> throw next
                    else -> emit(ChatEvent.Completed(next as AssistantTurn))
                }
            }
        }
    }

    private fun earlyLoop(primary: ChatModel, backup: ChatModel, backupWindow: Int, store: Store): AgentLoop {
        val setup = { window: Int -> CompactionSetup(window, prompt = PROMPT, background = true) }
        return AgentLoop(
            primary, ToolRegistry(listOf(Touch())), { ToolPolicy.ALLOW }, ApprovalGate { true }, store,
            AgentConfig(
                providerId = "primary", model = "main", modelLabel = "main (Primary)", compaction = setup(1_000),
                fallbacks = listOf(FallbackModel("b", "backup", "backup (B)", window = { FallbackWindow(setup(backupWindow), backupWindow) }) { backup }),
            ),
            ids = { "id${n++}" },
        )
    }

    @Test
    fun `a summary started before the fallback doesn't stop a larger backup from starting its own`() = runTest {
        // 720 of 1,000 starts one on the run's own model; the backup's own is due to start past 7,000 of 10,000.
        val primary = Early(delayMs = 1, summary, touch("c1", 720), quota)
        val backup = Early(delayMs = 1, summary, touch("c2", 7_200), touch("c3", 8_100), done)
        val store = Store().apply { messages += task }
        val events = earlyLoop(primary, backup, backupWindow = 10_000, store).run(conversation, listOf(task)).toList()

        assertIs<Outcome.Completed>(events.filterIsInstance<AgentEvent.Finished>().single().outcome)
        assertEquals(1, primary.summaries)
        assertEquals(1, events.count { it is AgentEvent.SummaryUnused }, "the first one is counted, not used")
        assertEquals(1, backup.summaries, "the backup's own was started early")
        val stored = store.messages.flatMap { it.parts }.filterIsInstance<Part.Checkpoint>().single()
        assertTrue(stored.coversUpTo != null, "and used at the threshold")
    }

    @Test
    fun `a summary still out on the model that failed isn't waited for`() = runTest {
        val primary = Early(delayMs = 1_000_000, summary, touch("c1", 720), quota)
        val backup = Early(delayMs = 1, summary, touch("c2", 850), done)
        val store = Store().apply { messages += task }
        val events = earlyLoop(primary, backup, backupWindow = 1_000, store).run(conversation, listOf(task)).toList()

        assertIs<Outcome.Completed>(events.filterIsInstance<AgentEvent.Finished>().single().outcome)
        assertTrue(testScheduler.currentTime < 1_000_000, "waited for the failed model: ${testScheduler.currentTime} ms")
        assertEquals("b", events.filterIsInstance<AgentEvent.Compacted>().single().providerId)
        assertEquals(1, events.count { it is AgentEvent.SummaryUnused })
    }

    @Test
    fun `a summary that failed with the model doesn't stop an equal backup from starting its own`() = runTest {
        val primary = Early(delayMs = 1, quota, touch("c1", 720), quota)
        val backup = Early(delayMs = 1, summary, touch("c2", 700), touch("c3", 850), done)
        val store = Store().apply { messages += task }
        val events = earlyLoop(primary, backup, backupWindow = 1_000, store).run(conversation, listOf(task)).toList()

        assertIs<Outcome.Completed>(events.filterIsInstance<AgentEvent.Finished>().single().outcome)
        val stored = store.messages.flatMap { it.parts }.filterIsInstance<Part.Checkpoint>().single()
        assertTrue(stored.coversUpTo != null, "the backup's own early summary was used at the threshold")
    }

    private companion object {
        const val PROMPT = "Summarise the chat."
        const val STEP_MS = 100L
    }
}
