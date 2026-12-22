package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A chat that fell back on Anthropic's server (refusals and fallback docs): the `fallback` block stays where it was
 * and needs the server-side fallback beta on every later request of the chat, whatever the model; other hosts don't
 * know the block. And what a mid-stream fallback's declined attempt leaves in the turn.
 */
class FallbackHistoryTest {
    private val user = Message("u", "c", Role.USER, listOf(Part.Text("hi")), 0)

    private fun model(model: String, client: io.ktor.client.HttpClient, baseUrl: String = "https://api.anthropic.com") =
        AnthropicChatModel(client, ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, baseUrl, model), "k")

    private val fallbackStream = anthropicSse(
        """{"type":"message_start","message":{"id":"msg_1","role":"assistant","content":[],"usage":{"input_tokens":10,"output_tokens":0}}}""",
        """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
        """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Let me "}}""",
        """{"type":"content_block_stop","index":0}""",
        """{"type":"content_block_start","index":1,"content_block":{"type":"fallback","from":{"model":"claude-opus-5-5"},"trigger":{"type":"refusal","category":"cyber"}}}""",
        """{"type":"content_block_stop","index":1}""",
        """{"type":"content_block_start","index":2,"content_block":{"type":"text","text":""}}""",
        """{"type":"content_block_delta","index":2,"delta":{"type":"text_delta","text":"Here it is."}}""",
        """{"type":"content_block_stop","index":2}""",
        """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":5}}""",
        """{"type":"message_stop"}""",
    )

    /** The chat after a reply that fell back on claude-opus-5-5. */
    private suspend fun fellBack(): List<Message> {
        val server = ScriptedServer(listOf(200 to fallbackStream))
        val turn = (model("claude-opus-5-5", server.client).stream(ChatRequest("sys", listOf(user), emptyList())).toList().last() as ChatEvent.Completed).turn
        assertTrue("\"type\":\"fallback\"" in turn.rawPayload!!)
        val reply = Message("a", "c", Role.ASSISTANT, listOf(Part.Text(turn.text)), 1, format = ApiFormat.ANTHROPIC_MESSAGES, rawPayload = turn.rawPayload)
        return listOf(user, reply, Message("u2", "c", Role.USER, listOf(Part.Text("more")), 2))
    }

    private fun blockTypes(body: kotlinx.serialization.json.JsonObject): List<String?> =
        body.getValue("messages").jsonArray[1].jsonObject.getValue("content").jsonArray.map { (it.jsonObject["type"] as? JsonPrimitive)?.content }

    @Test
    fun `the beta goes with every later request on any model, the block stays, fallbacks only where listed`() = runTest {
        val history = fellBack()
        listOf("claude-opus-5-6" to false, "claude-haiku-5-5" to false, "claude-opus-4-8" to false, "claude-opus-5-5" to true).forEach { (id, listed) ->
            val server = ScriptedServer(listOf(200 to anthropicHi))
            model(id, server.client).stream(ChatRequest("sys", history, emptyList())).toList()
            assertTrue("server-side-fallback-2026-07-01" in server.betas(0), "$id: ${server.betas(0)}")
            assertTrue("fallback" in blockTypes(server.json(0)), id)
            assertEquals(listed, server.json(0)["fallbacks"] != null, id)
        }
        // A chat that never fell back sends what it did: no beta on a model that isn't listed.
        val plain = ScriptedServer(listOf(200 to anthropicHi))
        model("claude-haiku-5-5", plain.client).stream(ChatRequest("sys", listOf(user), emptyList())).toList()
        assertFalse(plain.betas(0).any { it.startsWith("server-side-fallback") }, plain.betas(0).toString())
    }

    @Test
    fun `Bedrock and a gateway get no fallback block, and the stored turn keeps it`() = runTest {
        val history = fellBack()
        val stored = history[1].rawPayload
        listOf(
            model("anthropic.claude-opus-5-5", ScriptedServer(emptyList()).client, "https://bedrock-mantle.us-east-1.api.aws/anthropic"),
            model("claude-opus-5-5", ScriptedServer(emptyList()).client, "https://gateway.example.com"),
        ).forEach { m ->
            val types = blockTypes(m.buildBody(ChatRequest("sys", history, emptyList())))
            assertEquals(listOf("text", "text"), types)
        }
        assertEquals(stored, history[1].rawPayload)
    }

    @Test
    fun `before a mid-stream fallback, a server tool call stays with its result and one without a result goes`() = runTest {
        val stream = anthropicSse(
            """{"type":"message_start","message":{"id":"msg_1","role":"assistant","content":[],"usage":{"input_tokens":10,"output_tokens":0}}}""",
            """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"hmm"}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"sig-declined"}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"content_block_start","index":1,"content_block":{"type":"server_tool_use","id":"srvtoolu_1","name":"tool_search_tool_bm25"}}""",
            """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"query\":\"files\"}"}}""",
            """{"type":"content_block_stop","index":1}""",
            """{"type":"content_block_start","index":2,"content_block":{"type":"tool_search_tool_result","tool_use_id":"srvtoolu_1","content":{"type":"tool_search_tool_search_result","tool_references":[]}}}""",
            """{"type":"content_block_stop","index":2}""",
            """{"type":"content_block_start","index":3,"content_block":{"type":"server_tool_use","id":"srvtoolu_2","name":"tool_search_tool_bm25"}}""",
            """{"type":"content_block_delta","index":3,"delta":{"type":"input_json_delta","partial_json":"{\"query\":"}}""",
            """{"type":"content_block_start","index":4,"content_block":{"type":"tool_use","id":"toolu_1","name":"read_file","input":{}}}""",
            """{"type":"content_block_stop","index":4}""",
            """{"type":"content_block_start","index":5,"content_block":{"type":"compaction","content":"summary"}}""",
            """{"type":"content_block_stop","index":5}""",
            """{"type":"content_block_start","index":6,"content_block":{"type":"connector_text","text":"x"}}""",
            """{"type":"content_block_stop","index":6}""",
            """{"type":"content_block_start","index":7,"content_block":{"type":"text","text":"Partial"}}""",
            """{"type":"content_block_stop","index":7}""",
            """{"type":"content_block_start","index":8,"content_block":{"type":"fallback","from":{"model":"claude-opus-5-5"}}}""",
            """{"type":"content_block_stop","index":8}""",
            """{"type":"content_block_start","index":9,"content_block":{"type":"text","text":"Done."}}""",
            """{"type":"content_block_stop","index":9}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":5}}""",
            """{"type":"message_stop"}""",
        )
        val server = ScriptedServer(listOf(200 to stream))
        val turn = (model("claude-opus-5-5", server.client).stream(ChatRequest("sys", listOf(user), emptyList())).toList().last() as ChatEvent.Completed).turn
        val blocks = LlmJson.parseToJsonElement(turn.rawPayload!!).jsonArray.map { it.jsonObject }
        assertEquals(listOf("server_tool_use", "tool_search_tool_result", "text", "fallback", "text"), blocks.map { (it["type"] as JsonPrimitive).content })
        assertEquals("srvtoolu_1", (blocks[0]["id"] as JsonPrimitive).content)
        assertTrue(turn.toolCalls.isEmpty())
        assertEquals("PartialDone.", turn.text)
        assertNull(blocks.firstOrNull { (it["type"] as JsonPrimitive).content == "thinking" })
    }
}
