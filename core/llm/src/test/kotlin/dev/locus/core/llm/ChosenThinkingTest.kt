package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ReplyInfo
import dev.locus.core.model.Role
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Thinking on the Claude models that think only when asked, and its summary on Bedrock and Vertex (#895, [ChosenThinking]). */
class ChosenThinkingTest {
    @BeforeTest
    @AfterTest
    fun forget() = RejectedFields.clear()

    private val shown = """{"type":"adaptive","display":"summarized"}"""
    private val api = "https://api.anthropic.com"
    private val bedrock = "https://bedrock-mantle.us-east-1.api.aws/anthropic"
    private val vertex = "https://aiplatform.googleapis.com/v1/projects/my-project/locations/global/publishers/anthropic/models"
    private val opus = "claude-opus-4-8"

    private fun config(model: String = opus, baseUrl: String = api, effort: String = "high") =
        ProviderConfig("a", "Claude", ApiFormat.ANTHROPIC_MESSAGES, baseUrl, model, effort = effort)

    private fun user(id: String) = Message(id, "c", Role.USER, listOf(Part.Text("go on")), 0)
    private fun reply(id: String, model: String? = opus, on: Boolean? = null, raw: String = """[{"type":"text","text":"ok"}]""", calls: List<Part> = emptyList()) = Message(
        id, "c", Role.ASSISTANT, listOf(Part.Text("ok")) + calls + listOfNotNull(on?.let { Part.TurnThinking(model ?: opus, it) }), 0,
        format = ApiFormat.ANTHROPIC_MESSAGES, rawPayload = raw, reply = model?.let { ReplyInfo("a", it) },
    )

    private suspend fun send(config: ProviderConfig, messages: List<Message>, think: Boolean?, vararg replies: Pair<Int, String> = arrayOf(200 to anthropicHi)): Pair<ScriptedServer, AssistantTurn> {
        val server = ScriptedServer(replies.toList())
        val turn = AnthropicChatModel(server.client, config, "fake-key").stream(ChatRequest("sys", messages, emptyList(), think = think)).toList().last()
        return server to (turn as ChatEvent.Completed).turn
    }

    private fun JsonObject.thinking() = this["thinking"]?.toString()

    @Test
    fun `a new chat with a picked level asks these models to think, and records it`() = runTest {
        for (model in ChosenThinking.MODELS) {
            val (server, turn) = send(config(model), listOf(user("u1")), think = true)
            assertEquals(shown, server.json(0).thinking(), model)
            assertEquals(Part.TurnThinking(model, true), turn.turnThinking)
            // Nothing beside it: no beta of its own, and no field these models refuse with thinking.
            assertFalse(server.betas(0).any { "thinking" in it })
            assertTrue(listOf("temperature", "top_p", "top_k", "tool_choice").none { it in server.json(0) })
        }
    }

    @Test
    fun `without a level the request is byte for byte what it was`() = runTest {
        val body = """{"model":"$opus","max_tokens":64000,"stream":true,"system":[{"type":"text","text":"sys","cache_control":{"type":"ephemeral","ttl":"1h"}}],""" +
            """"messages":[{"role":"user","content":[{"type":"text","text":"go on","cache_control":{"type":"ephemeral"}}]}],"context_management":{"edits":[{"type":"compact_20260112"}]}}"""
        for (think in listOf(false, null)) {
            val (server, turn) = send(config(effort = ""), listOf(user("u1")), think)
            assertEquals(body, server.body(0))
            assertEquals(Part.TurnThinking(opus, false), turn.turnThinking)
        }
        // "Off" sends the lowest effort, and no thinking.
        val (off, _) = send(config(effort = "low"), listOf(user("u1")), think = false)
        assertEquals(body.replace(""","context_management"""", ""","output_config":{"effort":"low"},"context_management""""), off.body(0))
    }

    @Test
    fun `other models and hosts send the same with a picked level as without`() = runTest {
        val others = listOf(
            config("claude-opus-5-6"), config("claude-sonnet-5"), config("claude-haiku-4-5"), config("claude-opus-4-5"), config("claude-opus-4-8-custom"),
            config(baseUrl = "https://gateway.example.com"), config("anthropic.claude-opus-4-6-v1", bedrock), config("anthropic.claude-sonnet-4-6", bedrock),
        )
        for (c in others) {
            val (with, turn) = send(c, listOf(user("u1")), think = true)
            val (without, _) = send(c, listOf(user("u1")), think = null)
            assertEquals(without.body(0), with.body(0), c.model)
            assertNull(turn.turnThinking, c.model)
        }
    }

    @Test
    fun `a chat from before keeps its requests, now and later`() = runTest {
        for (old in listOf(reply("a1"), reply("a1", model = null))) {
            val chat = listOf(user("u1"), old, user("u2"))
            val (server, turn) = send(config(), chat, think = true)
            assertNull(server.json(0).thinking())
            assertNull(turn.turnThinking)
        }
        // Another model's replies don't count, nor does a chat whose replies a summary replaced: nothing is cached for this model.
        val (moved, _) = send(config(), listOf(user("u1"), reply("a1", model = "claude-sonnet-5"), user("u2")), think = true)
        assertEquals(shown, moved.json(0).thinking())
    }

    @Test
    fun `a chat follows the level, but not between a call and its result`() = runTest {
        suspend fun sent(on: Boolean, think: Boolean?) = send(config(), listOf(user("u1"), reply("a1", on = on), user("u2")), think).first.json(0).thinking()
        assertEquals(shown, sent(on = false, think = true))
        assertNull(sent(on = true, think = false))
        // A summary, a side question or a fork: as the chat's last reply was asked.
        assertEquals(shown, sent(on = true, think = null))
        assertNull(sent(on = false, think = null))

        val raw = """[{"type":"thinking","thinking":"plan","signature":"sig"},{"type":"redacted_thinking","data":"enc"},{"type":"tool_use","id":"t1","name":"look","input":{}}]"""
        val call = listOf(Part.ToolCall("t1", "look", "{}"))
        val result = Message("r1", "c", Role.TOOL, listOf(Part.ToolResult("t1", "look", "seen")), 0)
        for (on in listOf(true, false)) {
            val (server, turn) = send(config(), listOf(user("u1"), reply("a1", on = on, raw = raw, calls = call), result), think = !on)
            assertEquals(shown.takeIf { on }, server.json(0).thinking())
            assertEquals(Part.TurnThinking(opus, on), turn.turnThinking)
            // The blocks go back as they came.
            assertTrue(raw in server.body(0))
        }
    }

    @Test
    fun `Bedrock and Vertex get the summary for every documented form of a model id`() = runTest {
        val default = listOf(
            bedrock to "anthropic.claude-opus-5-5", bedrock to "eu.anthropic.claude-haiku-5-5", bedrock to "global.anthropic.claude-opus-5-6",
            bedrock to "us.anthropic.claude-sonnet-5-5-v1:0", bedrock to "arn:aws:bedrock:us-east-1:123456789012:inference-profile/global.anthropic.claude-sonnet-5-6",
            vertex to "claude-opus-5-6", vertex to "claude-sonnet-5@20260101",
        )
        for ((url, model) in default) assertEquals(shown, send(config(model, url), listOf(user("u1")), think = null).first.json(0).thinking(), model)
        val asked = listOf(bedrock to "us.anthropic.claude-opus-4-8", bedrock to "anthropic.claude-opus-4-7", vertex to "claude-opus-4-6", vertex to "claude-sonnet-4-6")
        for ((url, model) in asked) {
            assertEquals(shown, send(config(model, url), listOf(user("u1")), think = true).first.json(0).thinking(), model)
            assertNull(send(config(model, url), listOf(user("u1")), think = null).first.json(0).thinking(), model)
        }
        // Not known to think, or no model named at all.
        for ((url, model) in listOf(bedrock to "anthropic.claude-haiku-4-5", vertex to "claude-haiku-4-5@20251001", bedrock to "arn:aws:bedrock:us-east-1:123456789012:application-inference-profile/abc123")) {
            assertNull(send(config(model, url), listOf(user("u1")), think = true).first.json(0).thinking(), model)
        }
    }

    @Test
    fun `a refused thinking field is left out at once, and the chat never asks again`() = runTest {
        val refusals = listOf("thinking.adaptive.display: Extra inputs are not permitted", "adaptive thinking is not supported on this model", "thinking: Input tag 'adaptive' is not known")
        for (c in listOf(config(), config("claude-opus-5-5", vertex))) for (words in refusals) {
            RejectedFields.clear()
            val (server, turn) = send(c, listOf(user("u1")), true, anthropic400(words), 200 to anthropicHi)
            assertEquals(listOf(shown, null), listOf(server.json(0).thinking(), server.json(1).thinking()), words)
            assertNull(turn.turnThinking)
        }
        // A 400 about something else, a block in the history included, is the error it was, after one request.
        RejectedFields.clear()
        for (words in listOf("messages.1.content.0.thinking.signature: Field required", "max_tokens: too large")) {
            val server = ScriptedServer(listOf(anthropic400(words)))
            assertFailsWith<LlmException> { AnthropicChatModel(server.client, config(), "k").stream(ChatRequest("sys", listOf(user("u1")), emptyList(), think = true)).toList() }
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun `thinking counts from its start, though the summary comes at its end`() = runTest {
        val late = anthropicSse(
            """{"type":"message_start","message":{"id":"m","role":"assistant","content":[],"usage":{"input_tokens":1,"output_tokens":0}}}""",
            """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"Compared both."}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"s"}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""",
            """{"type":"message_stop"}""",
        )
        val events = AnthropicChatModel(ScriptedServer(listOf(200 to late)).client, config("claude-opus-5-6"), "k").stream(ChatRequest("sys", listOf(user("u1")), emptyList())).toList()
        assertEquals(listOf("", "Compared both."), events.filterIsInstance<ChatEvent.ReasoningDelta>().map { it.text })
    }
}
