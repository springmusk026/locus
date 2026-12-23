package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The 400 for a thinking block bound to another conversation (#782, [ThinkingBinding]): one rung per refusal (the
 * drop-block setting, then no thinking blocks, then the error), the marker on the turn that recovered, and what
 * later requests of the chat send. Any other 400 is the error it always was.
 */
class ThinkingBindingTest {
    @kotlin.test.BeforeTest
    @kotlin.test.AfterTest
    fun forgetRefusals() = RejectedFields.clear()

    private val mismatch = anthropic400(
        "messages.1.content.0: Invalid `signature` in `thinking` block. The block is bound to a different conversation. Remove the block, or set " +
            "`thinking.block_binding.prefix_mismatch_behavior` to \"drop_block\". That setting requires the `thinking-binding-controls-2026-08-01` " +
            "value in the `anthropic-beta` header.",
    )

    /** The same refusal worded around the tools: it names a schema, while strict tools were sent. */
    private val mismatchNamingTools = anthropic400(
        "messages.1.content.0: Invalid `signature` in `thinking` block. THE BLOCK IS BOUND TO A DIFFERENT CONVERSATION: tools.2.input_schema " +
            "changed since the block was made (strict schema).",
    )
    private val settingRefused = anthropic400("thinking.block_binding: Extra inputs are not permitted")

    private fun thought(id: String, signature: String, at: Long) = Message(
        id, "c", Role.ASSISTANT, listOf(Part.Text("ok")), at, format = ApiFormat.ANTHROPIC_MESSAGES,
        rawPayload = """[{"type":"thinking","thinking":"plan","signature":"$signature"},{"type":"redacted_thinking","data":"enc-$id"},{"type":"text","text":"ok"}]""",
    )
    private fun user(id: String, at: Long) = Message(id, "c", Role.USER, listOf(Part.Text("go on")), at)
    private val history = listOf(user("u1", 0), thought("a1", "sig-1", 1), user("u2", 2))

    private fun model(client: io.ktor.client.HttpClient, id: String = "claude-opus-5-5") =
        AnthropicChatModel(client, ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", id), "k")

    private fun JsonObject.binding(): JsonObject? = (this["thinking"] as? JsonObject)?.get("block_binding") as? JsonObject
    private fun JsonObject.thinkingBlocks(): Int = getValue("messages").jsonArray.sumOf { m ->
        m.jsonObject.getValue("content").jsonArray.count { (it.jsonObject["type"] as? JsonPrimitive)?.content in setOf("thinking", "redacted_thinking") }
    }

    @Test
    fun `one resend with the setting and its beta, and the turn says so`() = runTest {
        val server = ScriptedServer(listOf(mismatch, 200 to anthropicHi))
        val turn = (model(server.client).stream(ChatRequest("sys", history, emptyList())).toList().last() as ChatEvent.Completed).turn
        assertEquals(2, server.requests.size)
        assertNull(server.json(0).binding())
        assertFalse(ThinkingBinding.BETA in server.betas(0))
        assertEquals("""{"type":"adaptive","display":"summarized","block_binding":{"prefix_mismatch_behavior":"drop_block"}}""", server.json(1)["thinking"].toString())
        assertEquals(ThinkingBinding.BETA, server.betas(1).last())
        // The betas sent before keep their order; the new one comes last.
        assertEquals(server.betas(0), server.betas(1).dropLast(1))
        assertEquals(2, server.json(1).thinkingBlocks())
        assertEquals(Part.ThinkingDropped("claude-opus-5-5"), turn.thinkingDropped)
    }

    @Test
    fun `later requests of that chat send the setting at once, other chats and models don't`() = runTest {
        val marked = history + Message("a2", "c", Role.ASSISTANT, listOf(Part.Text("Hi"), Part.ThinkingDropped("claude-opus-5-5")), 3, format = ApiFormat.ANTHROPIC_MESSAGES, rawPayload = """[{"type":"text","text":"Hi"}]""") + user("u3", 4)
        val server = ScriptedServer(listOf(200 to anthropicHi))
        val turn = (model(server.client).stream(ChatRequest("sys", marked, emptyList())).toList().last() as ChatEvent.Completed).turn
        assertEquals(1, server.requests.size)
        assertEquals("drop_block", (server.json(0).binding()!!["prefix_mismatch_behavior"] as JsonPrimitive).content)
        assertTrue(ThinkingBinding.BETA in server.betas(0))
        // Started there: nothing new to record.
        assertNull(turn.thinkingDropped)
        // Another chat, and another model of this one.
        val other = ScriptedServer(listOf(200 to anthropicHi))
        model(other.client).stream(ChatRequest("sys", history, emptyList())).toList()
        assertNull(other.json(0).binding())
        val sonnet = ScriptedServer(listOf(200 to anthropicHi))
        model(sonnet.client, "claude-sonnet-5-5").stream(ChatRequest("sys", marked, emptyList())).toList()
        assertNull(sonnet.json(0).binding())
        assertFalse(ThinkingBinding.BETA in sonnet.betas(0))
    }

    @Test
    fun `a second refusal leaves every thinking block out, and a third is the error`() = runTest {
        val server = ScriptedServer(listOf(mismatch, mismatch, 200 to anthropicHi))
        val turn = (model(server.client).stream(ChatRequest("sys", history, emptyList())).toList().last() as ChatEvent.Completed).turn
        assertEquals(3, server.requests.size)
        assertEquals(0, server.json(2).thinkingBlocks())
        assertNull(server.json(2).binding())
        assertFalse(ThinkingBinding.BETA in server.betas(2))
        assertEquals(Part.ThinkingDropped("claude-opus-5-5", byHand = true), turn.thinkingDropped)
        // The setting refused as an unknown field goes straight to the last rung too.
        val gateway = ScriptedServer(listOf(mismatch, settingRefused, 200 to anthropicHi))
        model(gateway.client).stream(ChatRequest("sys", history, emptyList())).toList()
        assertEquals(0, gateway.json(2).thinkingBlocks())

        val refusing = ScriptedServer(listOf(mismatch))
        val e = assertFailsWith<LlmException> { model(refusing.client).stream(ChatRequest("sys", history, emptyList())).toList() }
        assertEquals(3, refusing.requests.size)
        assertEquals(httpError("Anthropic", 400, mismatch.second).message, e.message)
    }

    @Test
    fun `after a by-hand recovery, thinking before that turn stays out on every model, and from it on stays in`() {
        val recovered = Message(
            "a2", "c", Role.ASSISTANT, listOf(Part.Text("Hi"), Part.ThinkingDropped("claude-opus-5-5", byHand = true)), 3, format = ApiFormat.ANTHROPIC_MESSAGES,
            rawPayload = """[{"type":"thinking","thinking":"fresh","signature":"sig-2"},{"type":"text","text":"Hi"}]""",
        )
        val chat = history + recovered + user("u3", 4) + thought("a3", "sig-3", 5) + user("u4", 6)
        listOf("claude-opus-5-5", "claude-sonnet-5-5").forEach { id ->
            val body = model(ScriptedServer(emptyList()).client, id).buildBody(ChatRequest("sys", chat, emptyList()))
            val text = body.getValue("messages").toString()
            assertFalse("sig-1" in text || "enc-a1" in text, id)
            assertTrue("sig-2" in text && "sig-3" in text && "enc-a3" in text, id)
            assertNull(body.binding(), id)
        }
        // The store is untouched.
        assertTrue("sig-1" in history[1].rawPayload!!)
    }

    @Test
    fun `a chat already recovered by hand recovers again from a later mismatch`() = runTest {
        val recovered = Message(
            "a2", "c", Role.ASSISTANT, listOf(Part.Text("Hi"), Part.ThinkingDropped("claude-opus-5-5", byHand = true)), 3, format = ApiFormat.ANTHROPIC_MESSAGES,
            rawPayload = """[{"type":"thinking","thinking":"fresh","signature":"sig-2"},{"type":"text","text":"Hi"}]""",
        )
        val server = ScriptedServer(listOf(mismatch, 200 to anthropicHi))
        val turn = (model(server.client).stream(ChatRequest("sys", history + recovered + user("u3", 4), emptyList())).toList().last() as ChatEvent.Completed).turn
        assertEquals(2, server.requests.size)
        assertEquals(1, server.json(0).thinkingBlocks())
        assertEquals(0, server.json(1).thinkingBlocks())
        // Marked again, so what this turn thought is the first thinking later requests send.
        assertEquals(Part.ThinkingDropped("claude-opus-5-5", byHand = true), turn.thinkingDropped)
    }

    @Test
    fun `a gateway that refuses the setting in its own words gets the request without thinking`() = runTest {
        val server = ScriptedServer(listOf(mismatch, anthropic400("unknown beta flag"), 200 to anthropicHi))
        val gateway = AnthropicChatModel(server.client, ProviderConfig("g", "Proxy", ApiFormat.ANTHROPIC_MESSAGES, "https://proxy.example", "claude-opus-5-6"), "k")
        val turn = (gateway.stream(ChatRequest("sys", history, emptyList())).toList().last() as ChatEvent.Completed).turn
        assertEquals(0, server.json(2).thinkingBlocks())
        assertEquals(Part.ThinkingDropped("claude-opus-5-6", byHand = true), turn.thinkingDropped)
        // On Anthropic's own API another 400 is about something else.
        val own = ScriptedServer(listOf(mismatch, anthropic400("messages: something else"), 200 to anthropicHi))
        assertFailsWith<LlmException> { model(own.client).stream(ChatRequest("sys", history, emptyList())).toList() }
        assertEquals(2, own.requests.size)
    }

    @Test
    fun `naming tools and schemas while strict was sent, it's still the binding refusal`() = runTest {
        val strictTool = ToolSpec(
            "find", "Finds", LlmJson.parseToJsonElement("""{"type":"object","properties":{"q":{"type":"string"},"n":{"type":"integer"}},"required":["q","n"]}""").jsonObject, strict = true,
        )
        val server = ScriptedServer(listOf(mismatchNamingTools, 200 to anthropicHi))
        val events = model(server.client).stream(ChatRequest("sys", history, listOf(strictTool))).toList()
        assertEquals(2, server.requests.size)
        assertTrue("\"strict\":true" in server.body(1), "strict stays on")
        assertTrue(events.none { it == ChatEvent.StrictOff })
        assertTrue(server.json(1).binding() != null)
    }

    @Test
    fun `a strict refusal then the binding refusal, in one call`() = runTest {
        val strictTool = ToolSpec(
            "find", "Finds", LlmJson.parseToJsonElement("""{"type":"object","properties":{"q":{"type":"string"},"n":{"type":"integer"}},"required":["q","n"]}""").jsonObject, strict = true,
        )
        val strictRefusal = anthropic400("tools.0.custom.input_schema: For 'object' type, 'additionalProperties' must be explicitly set to false")
        val server = ScriptedServer(listOf(strictRefusal, mismatch, 200 to anthropicHi))
        val events = model(server.client).stream(ChatRequest("sys", history, listOf(strictTool))).toList()
        assertEquals(3, server.requests.size)
        assertFalse("\"strict\":true" in server.body(1))
        assertNull(server.json(1).binding())
        assertFalse("\"strict\":true" in server.body(2))
        assertTrue(server.json(2).binding() != null)
        assertEquals(ChatEvent.StrictOff, events.first())
        assertEquals(Part.ThinkingDropped("claude-opus-5-5"), (events.last() as ChatEvent.Completed).turn.thinkingDropped)
    }

    @Test
    fun `an ordinary 400 is thrown as before, after one request`() = runTest {
        val other = anthropic400("messages: roles must alternate between \"user\" and \"assistant\"")
        val server = ScriptedServer(listOf(other))
        val e = assertFailsWith<LlmException> { model(server.client).stream(ChatRequest("sys", history, emptyList())).toList() }
        assertEquals(1, server.requests.size)
        val before = httpError("Anthropic", 400, other.second)
        assertEquals(before.message, e.message)
        assertEquals(before.rawBody, e.rawBody)
        assertEquals(before.kind, e.kind)
        assertEquals(before.text, e.text)
        assertEquals(before.retryable, e.retryable)
    }
}
