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
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import dev.locus.core.model.ToolPairs
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Stop the moment a reply with calls is saved (#522): every call still gets its result, so the next request in the
 * chat isn't refused for a call without one.
 */
class StopAfterReplyTest {
    private val conversation = Conversation("c", "t", "p", "system", 0, 0)
    private val user = Message("u", "c", Role.USER, listOf(Part.Text("go")), 0)

    private class Scripted(private val turn: AssistantTurn) : ChatModel {
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow { emit(ChatEvent.Completed(turn)) }
    }

    private class Store : TranscriptStore {
        val messages = mutableListOf<Message>()
        override suspend fun append(message: Message) { messages += message }
        override suspend fun record(entry: AuditEntry) = Unit
    }

    private class Writes : Tool {
        var runs = 0
        override val risk = ToolRisk.WRITE
        override val spec = ToolSpec("write_file", "w", ObjectSchema().string("path", "p").integer("n", "n", required = false).build())
        override fun describe(args: JsonObject) = "write"
        override suspend fun execute(args: JsonObject): ToolResult = ToolResult("wrote").also { runs++ }
    }

    private val reply = AssistantTurn(
        "On it.",
        listOf(Part.ToolCall("k0", "write_file", """{"path":"a.txt","n":"5"}"""), Part.ToolCall("k1", "write_file", """{"path":"b.txt"}""")),
        StopReason.TOOL_USE, ApiFormat.OPENAI_CHAT, null,
    )

    @Test
    fun `stop as the reply with calls is saved still answers every call`() = runTest {
        val store = Store()
        val tool = Writes()
        var n = 0
        val loop = AgentLoop(Scripted(reply), ToolRegistry(listOf(tool)), { ToolPolicy.ALLOW }, { true }, store, AgentConfig(), ids = { "id${n++}" })
        val job = launch {
            val self = currentCoroutineContext()[Job]!!
            loop.run(conversation, listOf(user)).collect { event ->
                // The user taps Stop the moment the tool card appears.
                if (event is AgentEvent.MessageAppended && event.message.toolCalls.isNotEmpty()) self.cancel()
            }
        }
        job.join()

        assertEquals(0, tool.runs)
        assertTrue(ToolPairs.unanswered(store.messages).isEmpty(), store.messages.toString())
        val results = store.messages.single { it.role == Role.TOOL }.toolResults
        assertEquals(listOf("k0", "k1"), results.map { it.callId })
        assertTrue(results.all { it.isError && "Cancelled" in it.content }, results.toString())
    }
}
