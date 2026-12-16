package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.ToolSpec
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** MCP schemas cleaned for providers that take less than JSON Schema; anything else goes out untouched. */
class ProviderSchemasTest {
    private fun json(text: String): JsonObject = LlmJson.parseToJsonElement(text).jsonObject

    private val mcp = json(
        """
        {"type":"object","properties":{
          "limit":{"anyOf":[{"type":"integer"},{"type":"null"}],"description":"How many"},
          "owner":{"type":["string","null"]},
          "page":{"${'$'}ref":"#/${'$'}defs/Page"},
          "tags":{"type":"array","items":{"${'$'}ref":"#/definitions/Tag"}}
        },"required":["page"],
        "${'$'}defs":{"Page":{"type":"object","properties":{"size":{"type":"integer"}}}},
        "definitions":{"Tag":{"type":"string","enum":["a","null"]}}}
        """.trimIndent(),
    )

    @Test
    fun `Gemini - refs inlined, nullable instead of null unions, integer kept`() {
        assertEquals(
            json(
                """
                {"type":"object","properties":{
                  "limit":{"description":"How many","nullable":true,"type":"integer"},
                  "owner":{"type":"string","nullable":true},
                  "page":{"type":"object","properties":{"size":{"type":"integer"}}},
                  "tags":{"type":"array","items":{"type":"string","enum":["a","null"]}}
                },"required":["page"]}
                """.trimIndent(),
            ),
            ProviderSchemas.gemini(mcp),
        )
    }

    @Test
    fun `a recursive ref ends in an open object`() {
        val s = json("""{"type":"object","properties":{"n":{"${'$'}ref":"#/${'$'}defs/N"}},"${'$'}defs":{"N":{"type":"object","properties":{"next":{"${'$'}ref":"#/${'$'}defs/N"}}}}}""")
        assertEquals(
            json("""{"type":"object","properties":{"n":{"type":"object","properties":{"next":{"type":"object"}}}}}"""),
            ProviderSchemas.inlineRefs(s),
        )
    }

    @Test
    fun `schemas without those features are returned as they are`() {
        val plain = json("""{"type":"object","properties":{"q":{"type":"string"},"n":{"type":"integer"}},"required":["q"],"additionalProperties":false}""")
        assertSame(plain, ProviderSchemas.gemini(plain))
        assertSame(plain, ProviderSchemas.inlineRefs(plain))
        assertSame(mcp, ProviderSchemas.forHost("api.openai.com", mcp))
    }

    @Test
    fun `the OpenAI-compatible adapter cleans for Gemini only`() {
        val http = HttpClient(MockEngine { respond("") })
        fun sent(baseUrl: String): JsonObject {
            val model = OpenAiChatModel(http, ProviderConfig("g", "G", ApiFormat.OPENAI_CHAT, baseUrl, "m"), "k")
            val body = model.buildBody(ChatRequest("s", listOf(Message("u", "c", Role.USER, listOf(Part.Text("hi")), 0)), listOf(ToolSpec("t", "d", mcp)), "key"))
            return body.getValue("tools").jsonArray.single().jsonObject.getValue("function").jsonObject.getValue("parameters").jsonObject
        }
        assertEquals(ProviderSchemas.gemini(mcp), sent("https://generativelanguage.googleapis.com/v1beta/openai"))
        assertEquals(mcp, sent("https://openrouter.ai/api/v1"))
    }
}
