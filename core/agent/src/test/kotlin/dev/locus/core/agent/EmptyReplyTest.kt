package dev.locus.core.agent

import dev.locus.core.agent.tools.agentControlTools
import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.EmptyContent
import dev.locus.core.llm.LlmErrorText
import dev.locus.core.llm.OpenAiChatModel
import dev.locus.core.llm.StopReason
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPolicy
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Replies with no answer (#494): a Qwen-style server puts the whole reply in `reasoning_content` and leaves
 * `content` empty. Such a reply is never the task's answer and never goes back to the provider.
 */
class EmptyReplyTest {
    private val conversation = Conversation("c", "t", "p", "system", 0, 0)
    private val ask = Message("u", "c", Role.USER, listOf(Part.Text("summarise the file")), 0)

    /** Each reply: the reasoning it streams (null: none) and the finished turn. */
    private class ScriptedModel(vararg replies: Pair<String?, AssistantTurn>) : ChatModel {
        val queue = ArrayDeque(replies.toList())
        val requests = mutableListOf<ChatRequest>()
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
            requests += request.copy(messages = request.messages.toList())
            val (reasoning, turn) = queue.removeFirst()
            reasoning?.let { emit(ChatEvent.ReasoningDelta(it)) }
            emit(ChatEvent.Completed(turn))
        }
    }

    private class MemoryStore : TranscriptStore {
        val messages = mutableListOf<Message>()
        override suspend fun append(message: Message) { messages += message }
        override suspend fun record(entry: AuditEntry) = Unit
    }

    private fun turn(text: String, stop: StopReason = StopReason.END_TURN, calls: List<Part.ToolCall> = emptyList(), raw: String? = null, strict: Boolean = false) =
        AssistantTurn(text, calls, stop, ApiFormat.OPENAI_CHAT, raw, strictContent = strict)

    private val thinking = "The user wants a summary. I should read it first…"
    private fun reasoningOnly(text: String = "") = thinking to turn(text, raw = """{"tool_call_extra_content":{}}""")

    private var ids = 0
    private fun loop(model: ChatModel, store: TranscriptStore, config: AgentConfig = AgentConfig(modelLabel = "qwen4-35b (UncensoredLabs)")) = AgentLoop(
        model, ToolRegistry(agentControlTools()), { ToolPolicy.ALLOW }, ApprovalGate { true }, store, config,
        ids = { "id${ids++}" },
    )

    private fun outcome(events: List<AgentEvent>) = (events.last() as AgentEvent.Finished).outcome

    @Test
    fun `a reasoning-only reply is kept for its reasoning, asked once more, and the answer ends the task`() = runTest {
        val model = ScriptedModel(reasoningOnly("\n\n"), null to turn("Here is the summary."))
        val store = MemoryStore()
        val events = loop(model, store).run(conversation, listOf(ask)).toList()

        assertEquals(Outcome.Completed, outcome(events))
        assertEquals(2, model.requests.size)
        val kept = store.messages.first()
        assertEquals(listOf<Part>(Part.Reasoning(thinking, kept.reasoning!!.durationMs)), kept.parts, "only its reasoning: no text, no records")
        assertNull(kept.format, "no adapter takes it for its own turn")
        assertNull(kept.rawPayload)
        assertEquals("Here is the summary.", store.messages.last().text)
        // The second request is the first one again: the kept turn is not part of it.
        assertEquals(model.requests[0].messages, EmptyContent.sendable(model.requests[1].messages))
        assertTrue(EmptyContent.isEmptyAssistant(model.requests[1].messages.last()), "the kept turn, which every adapter leaves out")
    }

    @Test
    fun `two reasoning-only replies end the run with a failure that says so`() = runTest {
        val model = ScriptedModel(reasoningOnly(), reasoningOnly())
        val store = MemoryStore()
        val failed = outcome(loop(model, store).run(conversation, listOf(ask)).toList()) as Outcome.Failed

        assertEquals(2, model.requests.size, "asked once more, not in a loop")
        assertEquals(LlmErrorText.Kind.REASONING_ONLY, failed.error?.text?.kind)
        assertEquals(listOf("qwen4-35b (UncensoredLabs)"), failed.error?.text?.values)
        assertTrue(failed.message.startsWith("qwen4-35b (UncensoredLabs) returned only its reasoning, no answer."))
        assertEquals(2, store.messages.count { it.reasoning != null }, "both thoughts stay in the chat")
        assertTrue(store.messages.none { it.text.isNotEmpty() })
    }

    @Test
    fun `two replies with nothing at all say the reply was empty, and store nothing`() = runTest {
        val model = ScriptedModel(null to turn(""), null to turn(" "))
        val store = MemoryStore()
        val failed = outcome(loop(model, store).run(conversation, listOf(ask)).toList()) as Outcome.Failed

        assertEquals(LlmErrorText.Kind.EMPTY_REPLY, failed.error?.text?.kind)
        assertTrue(store.messages.isEmpty())
    }

    @Test
    fun `a refusal with no text is still a refusal`() = runTest {
        val model = ScriptedModel(null to turn("", StopReason.REFUSAL))
        val events = loop(model, MemoryStore()).run(conversation, listOf(ask)).toList()
        assertTrue(outcome(events) is Outcome.Refused)
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `an empty reply to the completion note means the task is done`() = runTest {
        val todos = """{"todos":[{"content":"Read it","status":"completed"},{"content":"Write the summary","status":"in_progress"}]}"""
        val model = ScriptedModel(
            null to turn("", StopReason.TOOL_USE, listOf(Part.ToolCall("t1", "todo_write", todos))),
            null to turn("Summary: it parses CSV."),
            reasoningOnly(),
        )
        val store = MemoryStore()
        val events = loop(model, store, AgentConfig(completionCheck = true)).run(conversation, listOf(ask)).toList()

        assertEquals(Outcome.Completed, outcome(events))
        assertEquals(3, model.requests.size, "no second try after the note")
        val note = store.messages.single { it.role == Role.USER && ModeNote.isAgentNote(it) }
        val last = store.messages.last()
        assertTrue(store.messages.indexOf(note) == store.messages.lastIndex - 1, "the thought follows the note")
        assertEquals(Role.ASSISTANT, last.role, "the chat ends on a turn, so it doesn't read as unfinished")
        assertTrue(last.text.isEmpty() && last.reasoning != null)
    }

    @Test
    fun `a reply cut off by the output limit with nothing to show fails at once and says so`() = runTest {
        val model = ScriptedModel(thinking to turn("", StopReason.MAX_TOKENS))
        val failed = outcome(loop(model, MemoryStore()).run(conversation, listOf(ask)).toList()) as Outcome.Failed
        assertEquals(1, model.requests.size, "the same request would hit the limit again")
        assertEquals(LlmErrorText.Kind.OUTPUT_LIMIT_NO_ANSWER, failed.error?.text?.kind)
    }

    @Test
    fun `an unanswered reply from the strict shape keeps the strict record`() = runTest {
        val model = ScriptedModel(thinking to turn("", strict = true), null to turn("Done."))
        val store = MemoryStore()
        loop(model, store).run(conversation, listOf(ask)).toList()
        assertEquals(listOf(Part.StrictContent), store.messages.first().parts.filterNot { it is Part.Reasoning })
        assertTrue(EmptyContent.strict(model.requests[1].messages), "the next request is built strict from the start")
    }

    @Test
    fun `a strict content reply is stored with its record`() = runTest {
        val model = ScriptedModel(null to turn("Done.", strict = true))
        val store = MemoryStore()
        loop(model, store).run(conversation, listOf(ask)).toList()
        assertTrue(Part.StrictContent in store.messages.single().parts)
    }

    // ---- A chat stored by 0.3.0, sent through the real adapter -------------------------------------------

    private val chatConfig = ProviderConfig("p", "UncensoredLabs", ApiFormat.OPENAI_CHAT, "https://api.example.test/v1", "qwen4-35b", requiresKey = false)

    /** A strict gateway: 400 `content_required` for an assistant message with null or missing content and no tool calls. */
    private class StrictGateway {
        val bodies = mutableListOf<JsonObject>()
        val refused = mutableListOf<Int>()
        val client = HttpClient(
            MockEngine { request ->
                val body = Json.parseToJsonElement((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject
                bodies += body
                val bad = body["messages"]!!.jsonArray.map { it.jsonObject }.any { m ->
                    m["role"]!!.jsonPrimitive.content == "assistant" && (m["content"] == null || m["content"] == JsonNull) && m["tool_calls"] == null
                }
                if (bad) {
                    refused += bodies.size - 1
                    respond(ByteReadChannel("""{"error":{"code":"content_required","message":"content is required"}}"""), HttpStatusCode.BadRequest, headersOf(HttpHeaders.ContentType, "application/json"))
                } else {
                    val ok = "data: {\"choices\":[{\"delta\":{\"content\":\"Still here.\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                    respond(ByteReadChannel(ok), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                }
            },
        )
    }

    @Test
    fun `a chat stored with a reasoning-only turn replays without a 400`() = runTest {
        // As 0.3.0 stored it: the reasoning-only reply as a finished turn, then the completion check's note, then the user's next message.
        val stored = listOf(
            Message("u0", "c", Role.USER, listOf(Part.Text("what does parse.py do?")), 0),
            Message("a0", "c", Role.ASSISTANT, listOf(Part.Reasoning(thinking, 1200)), 1, ApiFormat.OPENAI_CHAT),
            Message("n0", "c", Role.USER, listOf(Part.Text(ModeNote.wrap("Before you finish: open items."))), 2),
            Message("a1", "c", Role.ASSISTANT, listOf(Part.ToolCall("call_1", "todo_write", """{"todos":[]}""")), 3, ApiFormat.OPENAI_CHAT),
            Message("t1", "c", Role.TOOL, listOf(Part.ToolResult("call_1", "todo_write", "")), 4),
            Message("u1", "c", Role.USER, listOf(Part.Text("hello?")), 5),
        )
        val gateway = StrictGateway()
        val store = MemoryStore()
        val events = loop(OpenAiChatModel(gateway.client, chatConfig, null), store).run(conversation, stored).toList()

        assertEquals(Outcome.Completed, outcome(events))
        assertEquals(1, gateway.bodies.size, "accepted the first time")
        assertTrue(gateway.refused.isEmpty())
        val roles = gateway.bodies.single()["messages"]!!.jsonArray.map { it.jsonObject["role"]!!.jsonPrimitive.content }
        // The dropped turn's neighbours are one user message, so the roles alternate as they did.
        assertEquals(listOf("system", "user", "assistant", "tool", "user"), roles)
        val toolOutput = gateway.bodies.single()["messages"]!!.jsonArray[3].jsonObject["content"]!!.jsonPrimitive.content
        assertEquals("(no output)", toolOutput)
        assertEquals("Still here.", store.messages.last().text)
    }
}
