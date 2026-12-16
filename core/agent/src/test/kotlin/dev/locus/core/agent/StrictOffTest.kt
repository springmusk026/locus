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
 * A provider refused the chat's strict schemas and the adapter sent the request again without them
 * ([ChatEvent.StrictOff]): the chat is recorded as strict-off, so every later request of this run and of the
 * chat's later runs sends the same bytes, and the user sees nothing about it.
 */
class StrictOffTest {
    private class Recording(private val turns: List<AssistantTurn>) : ChatModel {
        val requests = mutableListOf<ChatRequest>()
        override val format = ApiFormat.ANTHROPIC_MESSAGES
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
            requests += request
            if (requests.size == 1) emit(ChatEvent.StrictOff)
            emit(ChatEvent.Completed(turns[minOf(requests.size - 1, turns.lastIndex)]))
        }
    }

    private class Store : TranscriptStore {
        val strictOff = mutableListOf<String>()
        override suspend fun append(message: Message) = Unit
        override suspend fun record(entry: AuditEntry) = Unit
        override suspend fun strictOff(conversationId: String) { strictOff += conversationId }
    }

    private class Echo : Tool {
        override val risk = ToolRisk.READ
        override val spec = ToolSpec("echo", "echo", ObjectSchema().integer("n", "n").build())
        override fun describe(args: JsonObject) = "echo"
        override suspend fun isObservation(args: JsonObject) = true
        override suspend fun execute(args: JsonObject) = ToolResult("ok")
    }

    @Test
    fun `the chat is recorded strict-off once and the run's later requests send no strict`() = runTest {
        val call = AssistantTurn("", listOf(Part.ToolCall("k1", "echo", """{"n":1}""")), StopReason.TOOL_USE, ApiFormat.ANTHROPIC_MESSAGES, null)
        val answer = AssistantTurn("Done.", emptyList(), StopReason.END_TURN, ApiFormat.ANTHROPIC_MESSAGES, null)
        val model = Recording(listOf(call, answer))
        val store = Store()
        var n = 0
        val events = AgentLoop(model, ToolRegistry(listOf(Echo()), strict = true), { ToolPolicy.ALLOW }, { true }, store, ids = { "id${n++}" })
            .run(Conversation("c", "t", "p", "system", 0, 0, toolDiscovery = "v3"), listOf(Message("u", "c", Role.USER, listOf(Part.Text("go")), 0)))
            .toList()
        assertEquals(listOf("c"), store.strictOff)
        assertEquals(2, model.requests.size)
        assertTrue(model.requests[0].tools.all { it.strict })
        assertTrue(model.requests[1].tools.none { it.strict })
        // Nothing for the user: no retry, no error.
        assertTrue(events.none { it is AgentEvent.Retrying })
        assertIs<Outcome.Completed>((events.last() as AgentEvent.Finished).outcome)
    }

    @Test
    fun `MCP servers are warmed once per run, before its first request`() = runTest {
        val order = mutableListOf<String>()
        val extras = object : DiscoverableTools {
            override suspend fun list() = DiscoverableTools.Listing(emptyList())
            override suspend fun warm() { order += "warm" }
            override fun route(name: String, arguments: JsonObject): Pair<String, JsonObject>? = null
        }
        val call = AssistantTurn("", listOf(Part.ToolCall("k1", "echo", """{"n":1}""")), StopReason.TOOL_USE, ApiFormat.ANTHROPIC_MESSAGES, null)
        val answer = AssistantTurn("Done.", emptyList(), StopReason.END_TURN, ApiFormat.ANTHROPIC_MESSAGES, null)
        val model = object : ChatModel {
            var n = 0
            override val format = ApiFormat.ANTHROPIC_MESSAGES
            override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
                order += "request"
                emit(ChatEvent.Completed(if (n++ == 0) call else answer))
            }
        }
        val registry = ToolRegistry(listOf(Echo(), Other())).deferring(setOf("echo"), extras)
        var n = 0
        AgentLoop(model, registry, { ToolPolicy.ALLOW }, { true }, Store(), ids = { "id${n++}" })
            .run(Conversation("c", "t", "p", "system", 0, 0, toolDiscovery = "v3"), listOf(Message("u", "c", Role.USER, listOf(Part.Text("go")), 0)))
            .toList()
        assertEquals(listOf("warm", "request", "request"), order)
    }

    private class Other : Tool {
        override val risk = ToolRisk.READ
        override val spec = ToolSpec("other", "other", ObjectSchema().build())
        override fun describe(args: JsonObject) = "other"
        override suspend fun execute(args: JsonObject) = ToolResult("ok")
    }
}
