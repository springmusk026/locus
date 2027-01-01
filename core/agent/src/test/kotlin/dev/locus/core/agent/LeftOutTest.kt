package dev.locus.core.agent

import dev.locus.core.llm.AnthropicChatModel
import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.GeminiChatModel
import dev.locus.core.llm.OpenAiChatModel
import dev.locus.core.llm.OpenAiResponsesModel
import dev.locus.core.llm.StopReason
import dev.locus.core.llm.wireBody
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.LeftOutMessages
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPolicy
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What the user left out of a chat's context isn't sent, and the rest still makes a valid request (docs/design/leave-out.md). */
class LeftOutTest {
    private val http = HttpClient(MockEngine { respond("") })
    private val models: List<ChatModel> = listOf(
        OpenAiChatModel(http, ProviderConfig("p", "O", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "anthropic/claude-opus-5.5"), "k"),
        OpenAiResponsesModel(http, ProviderConfig("p", "R", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-5.5"), "k"),
        AnthropicChatModel(http, ProviderConfig("p", "A", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5"), "k"),
        GeminiChatModel(http, ProviderConfig("p", "G", ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", "gemini-3-pro"), "k"),
    )

    /** One reply as [format] stores it: [text], its reasoning [sealed], and a call when [call] is given. */
    private fun raw(format: ApiFormat, text: String, sealed: String, call: String?): String = when (format) {
        ApiFormat.ANTHROPIC_MESSAGES -> """[{"type":"thinking","thinking":"hm","signature":"$sealed"},{"type":"text","text":"$text"}""" +
            call?.let { """,{"type":"tool_use","id":"$it","name":"read_file","input":{}}""" }.orEmpty() + "]"
        ApiFormat.OPENAI_RESPONSES -> """[{"type":"reasoning","id":"rs_$sealed","summary":[],"encrypted_content":"$sealed"},""" +
            """{"type":"message","id":"msg_$sealed","role":"assistant","content":[{"type":"output_text","text":"$text"}]}""" +
            call?.let { """,{"type":"function_call","id":"fc_$sealed","call_id":"$it","name":"read_file","arguments":"{}"}""" }.orEmpty() + "]"
        ApiFormat.GEMINI -> """{"parts":[{"text":"$text","thoughtSignature":"$sealed"}""" +
            call?.let { """,{"functionCall":{"name":"read_file","args":{},"id":"$it"},"thoughtSignature":"$sealed"}""" }.orEmpty() +
            """],"call_ids":[${call?.let { "\"$it\"" }.orEmpty()}]}"""
        else -> """{"reasoning_replay":{"source":"openrouter.ai|anthropic/claude-opus-5.5","details":[{"type":"reasoning.text","text":"hm","signature":"$sealed"}]}}"""
    }

    private fun reply(id: String, at: Long, format: ApiFormat, text: String, call: String? = null) = Message(
        id, "c", Role.ASSISTANT, listOfNotNull(Part.Text(text), call?.let { Part.ToolCall(it, "read_file", "{}") }), at, format,
        raw(format, text, "SEAL-$id", call),
    )

    private fun user(id: String, at: Long, text: String, vararg more: Part) = Message(id, "c", Role.USER, listOf(Part.Text(text)) + more, at)

    /** Ask, a step with a long log, its answer, a wrong message and its answer, then one written after the change. */
    private fun chat(format: ApiFormat) = listOf(
        user("u1", 1, "FIRST question"),
        reply("a1", 2, format, "LOOKING", call = "call_1"),
        Message("t1", "c", Role.TOOL, listOf(Part.ToolResult("call_1", "read_file", "HUGE LOG ".repeat(500))), 3),
        reply("a2", 4, format, "ANSWER"),
        user("u2", 5, "WRONG message for evil.example", Part.Attachment("a.txt", "text/plain", "/a.txt", "attachments/a.txt", 3)),
        reply("a3", 6, format, "SECOND"),
        user("u3", 7, "LATER"),
        reply("a4", 8, format, "THIRD"),
        user("u4", 9, "NOW"),
    )

    private fun body(model: ChatModel, messages: List<Message>) = model.wireBody(ChatRequest("system", messages, emptyList(), "k")).toString()

    @Test
    fun `nothing left out sends the very same transcript`() {
        val chat = chat(ApiFormat.OPENAI_CHAT)
        assertSame(chat, LeftOut.view(chat, null))
        assertSame(chat, LeftOut.view(chat, LeftOutMessages()))
        assertSame(chat, LeftOut.view(chat, LeftOutMessages().with("elsewhere", true, 9)))
    }

    @Test
    fun `a result, a message and a reply leave every provider's request, and the call keeps its result`() {
        for (model in models) {
            val chat = chat(requireNotNull(model.format))
            assertTrue("HUGE LOG" in body(model, chat), "${model.format}")
            val out = LeftOutMessages().with(LeftOutMessages.step("a1", "call_1"), true, 7).with("u2", true, 7).with("a3", true, 7)
            val sent = LeftOut.view(chat, out)
            val body = body(model, sent)
            listOf("HUGE LOG", "WRONG", "a.txt", "SECOND", "evil.example").forEach { assertFalse(it in body, "${model.format} still sends $it") }
            listOf("FIRST", "LOOKING", "ANSWER", "LATER", "THIRD", "NOW", LeftOut.RESULT, LeftOut.MESSAGE, LeftOut.REPLY).forEach { assertTrue(it in body, "${model.format} lost $it") }
            assertEquals(chat.map { it.id to it.role }, sent.map { it.id to it.role })
            assertEquals(listOf("call_1"), sent.flatMap { it.toolResults }.map { it.callId })
            // The call itself, and its result.
            assertTrue(Regex("call_1").findAll(body).count() >= 2, "${model.format}: $body")
        }
    }

    @Test
    fun `reasoning sealed against the old words isn't sent back, what was written since is`() {
        for (model in models.filter { it.format != ApiFormat.ANTHROPIC_MESSAGES }) {
            val body = body(model, LeftOut.view(chat(requireNotNull(model.format)), LeftOutMessages().with("u2", true, 7)))
            assertFalse("SEAL-a3" in body, "${model.format}")
            listOf("SEAL-a1", "SEAL-a4").forEach { assertTrue(it in body, "${model.format}: $it") }
        }
    }

    @Test
    fun `a job that only reads the chat gets neither the words nor a line in their place`() {
        val chat = chat(ApiFormat.OPENAI_CHAT)
        assertSame(chat, LeftOut.view(chat, null))
        assertEquals(chat, LeftOut.without(chat, null))
        val read = LeftOut.without(chat, LeftOutMessages().with("a1", true, 9).with("u2", true, 9).with("a3", true, 9))
        // The step stays, without what was said beside it.
        assertEquals(chat.map { it.id } - setOf("u2", "a3"), read.map { it.id })
        assertEquals(listOf("call_1"), read.single { it.id == "a1" }.toolCalls.map { it.id })
        listOf("LOOKING", "WRONG", LeftOut.MESSAGE, LeftOut.REPLY).forEach { words -> assertTrue(read.none { words in it.text }, words) }
    }

    /** Anthropic is asked to drop the blocks that don't match, so its adapter keeps them; only a left-out reply's own go. */
    @Test
    fun `Anthropic keeps its thinking except in a reply that is left out`() {
        val model = models.single { it.format == ApiFormat.ANTHROPIC_MESSAGES }
        val body = body(model, LeftOut.view(chat(ApiFormat.ANTHROPIC_MESSAGES), LeftOutMessages().with("a1", true, 9)))
        assertFalse("SEAL-a1" in body || "LOOKING" in body, body)
        listOf("SEAL-a2", "SEAL-a3", "tool_use", "HUGE LOG").forEach { assertTrue(it in body, it) }
    }

    @Test
    fun `included again, the words are back and the reasoning written without them stays out`() {
        val model = models[1]
        val out = LeftOutMessages().with("u2", true, 5).with("u2", false, 9)
        val body = body(model, LeftOut.view(chat(ApiFormat.OPENAI_RESPONSES), out))
        assertTrue("WRONG" in body)
        listOf("SEAL-a3", "SEAL-a4").forEach { assertFalse(it in body, it) }
        assertTrue("SEAL-a1" in body)
    }

    /** Chats from before call ids were unique reuse `call_1` in every step (#521). */
    @Test
    fun `only the result of that reply's call goes when a call id comes back`() {
        val f = ApiFormat.OPENAI_CHAT
        val chat = listOf(
            user("u1", 1, "hi"),
            reply("a1", 2, f, "one", "call_1"), Message("t1", "c", Role.TOOL, listOf(Part.ToolResult("call_1", "read_file", "FIRST")), 3),
            reply("a2", 4, f, "two", "call_1"), Message("t2", "c", Role.TOOL, listOf(Part.ToolResult("call_1", "read_file", "SECOND", isError = true)), 5),
        )
        val sent = LeftOut.view(chat, LeftOutMessages().with(LeftOutMessages.step("a2", "call_1"), true, 5)).flatMap { it.toolResults }
        assertEquals(listOf("FIRST", LeftOut.RESULT), sent.map { it.content })
        assertEquals(listOf(false, true), sent.map { it.isError })
    }

    @Test
    fun `what Locus said about files it put back stays, other notes and results go`() {
        val undone = ModeNote.wrap(ModeNote.userUndid(listOf("main.kt")))
        val m = user("u1", 1, "go", Part.Text(undone), Part.Text(ModeNote.wrap(ModeNote.PLAN_MODE)), Part.Text(ModeNote.result("a page's words")))
        val sent = LeftOut.view(listOf(m), LeftOutMessages().with("u1", true, 1)).single()
        assertEquals(LeftOut.MESSAGE + undone, sent.text)
    }

    @Test
    fun `a summary doesn't keep a left-out message word for word, and still knows what was read`() {
        val page = Message("t", "c", Role.TOOL, listOf(Part.ToolResult("w", "fetch_url", UntrustedContent.wrap("a page", "note"))), 3)
        val chat = listOf(user("u1", 1, "keep this"), user("u2", 2, "drop this"), reply("a", 2, ApiFormat.OPENAI_CHAT, "x", "w"), page)
        val out = LeftOutMessages().with("u2", true, 3).with(LeftOutMessages.step("a", "w"), true, 3)
        val checkpoint = Compaction.checkpoint("summary", chat, leftOut = out)
        assertEquals(listOf("keep this"), checkpoint.recentUserMessages)
        assertEquals(Compaction.checkpoint("summary", chat).untrustedSources, checkpoint.untrustedSources)
        assertTrue(checkpoint.untrustedSources.isNotEmpty())
    }

    @Test
    fun `a copy of the chat leaves out the same, by its own ids`() {
        val out = LeftOutMessages().with("u1", true, 4).with(LeftOutMessages.step("a1", "k"), true, 4).with("gone", true, 4)
        assertEquals(LeftOutMessages(setOf("U", "A:k"), setOf("U", "A:k"), 4), out.copied(mapOf("u1" to "U", "a1" to "A")))
    }

    private class Recorder(override val format: ApiFormat) : ChatModel {
        val requests = mutableListOf<ChatRequest>()
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
            requests += request
            emit(ChatEvent.Completed(AssistantTurn("Done.", emptyList(), StopReason.END_TURN, format, null)))
        }
    }

    @Test
    fun `the loop sends the view and stores nothing of it`() = runTest {
        val model = Recorder(ApiFormat.OPENAI_CHAT)
        val stored = mutableListOf<Message>()
        val store = object : TranscriptStore {
            override suspend fun append(message: Message) { stored += message }
            override suspend fun record(entry: AuditEntry) = Unit
        }
        val config = AgentConfig(leftOut = LeftOutMessages().with("u2", true, 8))
        AgentLoop(model, ToolRegistry(emptyList()), { ToolPolicy.ALLOW }, ApprovalGate { true }, store, config, ids = { "id" })
            .run(Conversation("c", "t", "p", "system", 0, 0), chat(ApiFormat.OPENAI_CHAT)).toList()
        assertTrue(model.requests.single().messages.none { "WRONG" in it.text })
        assertTrue(stored.none { LeftOut.MESSAGE in it.text })
    }

    @Test
    fun `a message taken back names no host and asks for nothing`() {
        val chat = chat(ApiFormat.OPENAI_CHAT)
        assertTrue("evil.example" in Taint.hostsIn(trustedUserMessages(chat)))
        assertFalse("evil.example" in Taint.hostsIn(trustedUserMessages(LeftOut.standing(chat, LeftOutMessages().with("u2", true, 9)))))
    }
}
