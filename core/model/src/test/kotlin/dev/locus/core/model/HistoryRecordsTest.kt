package dev.locus.core.model

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

/** The found-tool and thinking-recovery records (#782, #783) are stored and read back exactly. */
class HistoryRecordsTest {
    // The same settings as the database's (core/data ConversationRepository.json).
    private val json = Json { ignoreUnknownKeys = true; classDiscriminator = "kind" }
    private val parts = ListSerializer(Part.serializer())

    @Test
    fun `found tools and a thinking recovery round-trip`() {
        val schema = Json.parseToJsonElement("""{"type":"object","properties":{"kind":{"type":"string","enum":["a","b"]}},"required":["kind"],"additionalProperties":false}""") as JsonObject
        val stored = listOf(
            Part.Text("ok"),
            Part.FoundTools(listOf(FoundTool("mcp__linear__create_issue", "Linear: Creates an issue", schema, strict = true), FoundTool("mcp__x__y", "Y", JsonObject(emptyMap())))),
            Part.ThinkingDropped("claude-opus-5-5"),
            Part.ThinkingDropped("anthropic.claude-opus-5-5", byHand = true),
        )
        val text = json.encodeToString(parts, stored)
        assertEquals(stored, json.decodeFromString(parts, text))
        assertEquals(
            """[{"kind":"text","text":"ok"},{"kind":"found_tools","tools":[{"name":"mcp__linear__create_issue","description":"Linear: Creates an issue",""" +
                """"inputSchema":{"type":"object","properties":{"kind":{"type":"string","enum":["a","b"]}},"required":["kind"],"additionalProperties":false},""" +
                """"strict":true},{"name":"mcp__x__y","description":"Y","inputSchema":{}}]},{"kind":"thinking_dropped","model":"claude-opus-5-5"},""" +
                """{"kind":"thinking_dropped","model":"anthropic.claude-opus-5-5","byHand":true}]""",
            text,
        )
    }
}
