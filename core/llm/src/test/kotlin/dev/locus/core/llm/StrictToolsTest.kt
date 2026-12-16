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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Provider strict tool mode for chats created with it (docs/design/mcp-connectors.md, "Strict tool mode"):
 * which schemas qualify per provider, what's changed to make them fit, which tools are chosen within
 * Anthropic's per-request limits, and the exact JSON each adapter sends. Older chats send what they always did.
 */
class StrictToolsTest {
    private val http = HttpClient(MockEngine { respond("") })
    private fun json(text: String): JsonObject = LlmJson.parseToJsonElement(text).jsonObject
    private fun spec(name: String, schema: String, strict: Boolean = true) = ToolSpec(name, "Does $name", json(schema), strict)

    private val typed = """{"type":"object","properties":{"q":{"type":"string"},"limit":{"type":"integer"}},"required":["q"],"additionalProperties":false}"""
    private val allRequired = """{"type":"object","properties":{"q":{"type":"string"},"n":{"type":"integer"}},"required":["q","n"]}"""

    @Test
    fun `Anthropic eligibility and the lossless change`() {
        // additionalProperties: false is added where it's missing.
        assertEquals(
            json("""{"type":"object","properties":{"a":{"type":"object","properties":{"b":{"type":"boolean"}},"additionalProperties":false}},"additionalProperties":false}"""),
            StrictSchema.anthropic(json("""{"type":"object","properties":{"a":{"type":"object","properties":{"b":{"type":"boolean"}}}}}""")),
        )
        assertEquals(json(typed), StrictSchema.anthropic(json(typed)))
        val refused = listOf(
            """{"type":"object","properties":{"n":{"oneOf":[{"type":"integer"},{"type":"string"}]}}}""",
            """{"type":"object","properties":{"meta":{"type":"object"}}}""",
            """{"type":"object","properties":{"s":{"type":"string","pattern":"^(?!a)"}}}""",
            """{"type":"object","properties":{"x":{"type":"string"}},"additionalProperties":true}""",
            """{"type":"object","properties":{"n":{"${'$'}ref":"#/${'$'}defs/N"}},"${'$'}defs":{"N":{"type":"object","properties":{"next":{"${'$'}ref":"#/${'$'}defs/N"}}}}}""",
            """{"type":"object","properties":{"x":{"${'$'}ref":"https://elsewhere/x"}}}""",
            """{"type":"object","properties":{"x":{"type":"string","examples":["a"]}}}""",
            """{"type":"array","items":{"type":"string"}}""",
        )
        refused.forEach { assertNull(StrictSchema.anthropic(json(it)), it) }
        // A non-recursive ref, anyOf with null, and date formats are fine.
        val ok = """{"type":"object","properties":{"p":{"${'$'}ref":"#/${'$'}defs/P"},"d":{"anyOf":[{"type":"string","format":"date"},{"type":"null"}]}},"${'$'}defs":{"P":{"type":"object","properties":{"id":{"type":"integer"}},"additionalProperties":false}},"additionalProperties":false}"""
        assertEquals(json(ok), StrictSchema.anthropic(json(ok)))
    }

    @Test
    fun `OpenAI takes only tools whose arguments are all required`() {
        assertNull(StrictSchema.openAi(json(typed)))
        assertEquals(json(allRequired.dropLast(1) + ""","additionalProperties":false}"""), StrictSchema.openAi(json(allRequired)))
        assertNull(StrictTools.openAi(spec("t", allRequired, strict = false), "gpt-5.5"))
    }

    @Test
    fun `Anthropic choice stays within the per-request limits, declared tools first, typed ones before the rest`() {
        val many = (1..30).map { spec("t%02d".format(it), typed) }
        val chosen = StrictTools.anthropic(many, emptyList())
        // One optional parameter each: 24 fit the optional budget, under the 20-tool cap.
        assertEquals(StrictTools.ANTHROPIC_MAX_TOOLS, chosen.size)
        assertEquals(many.take(20).map { it.name }, chosen.keys.toList())
        val untyped = spec("a_strings", """{"type":"object","properties":{"q":{"type":"string"}},"required":["q"]}""")
        val mcp = spec("mcp__x__list", typed)
        val small = StrictTools.anthropic(listOf(untyped, spec("z_typed", typed)), listOf(mcp))
        assertEquals(listOf("z_typed", "a_strings", "mcp__x__list"), small.keys.toList())
        // Optional parameters across tools: 5 tools with 6 optional ones each stop at 24.
        val six = """{"type":"object","properties":{${(1..6).joinToString(",") { "\"o$it\":{\"type\":\"integer\"}" }}}}"""
        assertEquals(4, StrictTools.anthropic((1..5).map { spec("s$it", six) }, emptyList()).size)
        // Union-typed parameters: 16 at most.
        val unions = """{"type":"object","properties":{${(1..5).joinToString(",") { "\"u$it\":{\"type\":[\"integer\",\"null\"]}" }}},"required":[${(1..5).joinToString(",") { "\"u$it\"" }}]}"""
        assertEquals(3, StrictTools.anthropic((1..5).map { spec("u$it", unions) }, emptyList()).size)
        // Tools of an older chat are never strict.
        assertTrue(StrictTools.anthropic(listOf(spec("old", typed, strict = false)), emptyList()).isEmpty())
    }

    private fun request(tools: List<ToolSpec>) = ChatRequest("sys", listOf(Message("u", "c", Role.USER, listOf(Part.Text("hi")), 0)), tools, "key")

    @Test
    fun `Anthropic sends strict true with the strict schema, only on its own API and a model that has it`() {
        val model = AnthropicChatModel(http, ProviderConfig("a", "A", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5"), "k")
        val tools = model.buildBody(request(listOf(spec("find", typed), spec("free", """{"type":"object","properties":{"m":{"type":"object"}}}""")))).getValue("tools").jsonArray.map { it.jsonObject }
        val find = tools.single { it["name"] == JsonPrimitive("find") }
        assertEquals(JsonPrimitive(true), find["strict"])
        assertEquals(json(typed), find["input_schema"])
        assertFalse("strict" in tools.single { it["name"] == JsonPrimitive("free") })
        val gateway = AnthropicChatModel(http, ProviderConfig("a", "A", ApiFormat.ANTHROPIC_MESSAGES, "https://gateway.example/v1", "claude-opus-5-5"), "k")
        val older = AnthropicChatModel(http, ProviderConfig("a", "A", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-sonnet-4-5"), "k")
        listOf(gateway, older).forEach { m -> assertFalse("\"strict\"" in m.buildBody(request(listOf(spec("find", typed)))).toString()) }
        // An older chat's tools are sent byte for byte as before.
        assertFalse("\"strict\"" in model.buildBody(request(listOf(spec("find", typed, strict = false)))).toString())
    }

    @Test
    fun `OpenAI Chat and Responses send strict only for an all-required tool on OpenAI's own API`() {
        val chat = OpenAiChatModel(http, ProviderConfig("o", "O", ApiFormat.OPENAI_CHAT, "https://api.openai.com/v1", "gpt-5.5"), "k")
        val fns = chat.buildBody(request(listOf(spec("both", allRequired), spec("opt", typed)))).getValue("tools").jsonArray.map { it.jsonObject.getValue("function").jsonObject }
        assertEquals(JsonPrimitive(true), fns.single { it["name"] == JsonPrimitive("both") }["strict"])
        assertEquals(JsonPrimitive(false), fns.single { it["name"] == JsonPrimitive("both") }.getValue("parameters").jsonObject["additionalProperties"])
        assertFalse("strict" in fns.single { it["name"] == JsonPrimitive("opt") })
        val compat = OpenAiChatModel(http, ProviderConfig("o", "O", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "x"), "k")
        assertFalse("\"strict\"" in compat.buildBody(request(listOf(spec("both", allRequired)))).toString())

        val responses = OpenAiResponsesModel(http, ProviderConfig("o", "O", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-5.5"), "k")
        val rt = responses.buildBody(request(listOf(spec("both", allRequired), spec("opt", typed)))).getValue("tools").jsonArray.map { it.jsonObject }
        assertEquals(JsonPrimitive(true), rt.single { it["name"] == JsonPrimitive("both") }["strict"])
        assertEquals(JsonPrimitive(false), rt.single { it["name"] == JsonPrimitive("opt") }["strict"])
        val plan = OpenAiResponsesModel(http, ProviderConfig("o", "ChatGPT", ApiFormat.CHATGPT, "https://chatgpt.com/backend-api/codex", "gpt-5.5"), null)
        // The plan route wraps functions in a namespace; none is strict there.
        val planTools = plan.buildBody(request(listOf(spec("both", allRequired)))).toString()
        assertTrue("\"strict\":false" in planTools && "\"strict\":true" !in planTools, planTools)
    }

    private val d = "${'$'}"

    @Test
    fun `Anthropic fixtures measured live on 2026-12-16`() {
        // Accepted and answered with typed values: date-time, default, a plain pattern, anyOf [integer, null].
        val accepted = """{"type":"object","properties":{"at":{"type":"string","format":"date-time"},"n":{"type":"integer","default":5},""" +
            """"code":{"type":"string","pattern":"^[A-Z]{3}${d}"},"limit":{"anyOf":[{"type":"integer"},{"type":"null"}]}},"required":["at"]}"""
        assertEquals(json(accepted.dropLast(1) + ""","additionalProperties":false}"""), StrictSchema.anthropic(json(accepted)))
        // 400 "not supported": minimum on an integer. It's never sent: it moves into the description (next test).
        assertFalse("minimum" in StrictSchema.anthropic(json("""{"type":"object","properties":{"n":{"type":"integer","minimum":1}}}"""))!!.toString())
        // A pattern with lookaround or a backreference isn't in the supported regex subset.
        assertNull(StrictSchema.anthropic(json("""{"type":"object","properties":{"s":{"type":"string","pattern":"(a)\\1"}}}""")))
    }

    @Test
    fun `allOf of two or more branches never goes strict`() {
        val twoObjects = """{"type":"object","properties":{"a":{"allOf":[{"type":"object","properties":{"x":{"type":"string"}}},{"type":"object","properties":{"y":{"type":"string"}}}]}}}"""
        val withRef = """{"type":"object","properties":{"a":{"allOf":[{"${d}ref":"#/${d}defs/A"},{"description":"more"}]}},"${d}defs":{"A":{"type":"object","properties":{"x":{"type":"string"}}}}}"""
        listOf(twoObjects, withRef).forEach { assertNull(StrictSchema.anthropic(json(it)), it) }
        // One branch is just a wrapper.
        assertTrue(StrictSchema.anthropic(json("""{"type":"object","properties":{"a":{"allOf":[{"type":"string"}]}}}""")) != null)
    }

    @Test
    fun `cost counts each use of a definition, through refs and allOf`() {
        val defs = """"${d}defs":{"P":{"type":"object","properties":{"a":{"type":"integer"},"b":{"type":"integer"},"c":{"anyOf":[{"type":"integer"},{"type":"null"}]}}}}"""
        val twice = json("""{"type":"object","properties":{"x":{"${d}ref":"#/${d}defs/P"},"y":{"allOf":[{"${d}ref":"#/${d}defs/P"}]}},"required":["x","y"],$defs}""")
        assertEquals(StrictSchema.Cost(optional = 6, unions = 2), StrictSchema.cost(twice))
        // A definition nobody uses costs nothing.
        assertEquals(StrictSchema.Cost(0, 0), StrictSchema.cost(json("""{"type":"object","properties":{"q":{"type":"string"}},"required":["q"],$defs}""")))
        // So a tool whose refs reach past the limits isn't chosen, though its own properties look small.
        val big = """"${d}defs":{"B":{"type":"object","properties":{${(1..13).joinToString(",") { "\"o$it\":{\"type\":\"integer\"}" }}}}}"""
        val reused = spec("reused", """{"type":"object","properties":{"a":{"${d}ref":"#/${d}defs/B"},"b":{"${d}ref":"#/${d}defs/B"}},"required":["a","b"],$big}""")
        assertTrue(StrictTools.anthropic(listOf(reused), emptyList()).isEmpty())
        // The limits are shared with deferred tools.
        val twelve = spec("twelve", """{"type":"object","properties":{${(1..12).joinToString(",") { "\"o$it\":{\"type\":\"integer\"}" }}}}""")
        val chosen = StrictTools.anthropic(listOf(twelve, twelve.copy(name = "twelve2")), listOf(spec("mcp__x__one", typed)))
        assertEquals(listOf("twelve", "twelve2"), chosen.keys.toList())
    }

    @Test
    fun `free-form and no-argument objects, untyped properties and arrays without items stay non-strict`() {
        val refused = listOf(
            """{"type":"object"}""",
            """{"type":"object","properties":{}}""",
            """{"type":"object","properties":{"m":{"type":"object","properties":{}}}}""",
            """{"type":"object","properties":{"m":{"type":"object","additionalProperties":{"type":"string"}}}}""",
            """{"type":"object","properties":{"x":{"description":"anything"}},"required":["x"]}""",
            """{"type":"object","properties":{"l":{"type":"array"}},"required":["l"]}""",
        )
        refused.forEach {
            assertNull(StrictSchema.anthropic(json(it)), it)
            assertNull(StrictSchema.openAi(json(it)), it)
        }
    }

    @Test
    fun `OpenAI fine-tuned models get no strict tools`() {
        val all = """{"type":"object","properties":{"q":{"type":"string"},"n":{"type":"integer"}},"required":["q","n"]}"""
        val ft = OpenAiChatModel(http, ProviderConfig("o", "O", ApiFormat.OPENAI_CHAT, "https://api.openai.com/v1", "ft:gpt-4.1-mini:acme::abc"), "k")
        assertFalse("\"strict\":true" in ft.buildBody(request(listOf(spec("both", all)))).toString())
        val responses = OpenAiResponsesModel(http, ProviderConfig("o", "O", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "ft:gpt-4.1-mini:acme::abc"), "k")
        assertFalse("\"strict\":true" in responses.buildBody(request(listOf(spec("both", all)))).toString())
    }

    @Test
    fun `Anthropic - bounds it doesn't take move into the description in words, zod's sentinels without a word`() {
        // pydantic (fetch): ge/le, a URL's length.
        val fetch = json(
            """{"type":"object","properties":{"url":{"type":"string","format":"uri","minLength":1,"maxLength":2083,"description":"URL to fetch"},""" +
                """"max_length":{"type":"integer","default":5000,"minimum":1,"maximum":999999,"description":"Maximum number of characters to return"}},"required":["url"]}""",
        )
        assertEquals(
            json(
                """{"type":"object","properties":{"url":{"type":"string","format":"uri","description":"URL to fetch. Must be at least 1 and at most 2083 characters long."},""" +
                    """"max_length":{"type":"integer","default":5000,"description":"Maximum number of characters to return. Must be at least 1 and at most 999999."}},"required":["url"],"additionalProperties":false}""",
            ),
            StrictSchema.anthropic(fetch),
        )
        // zod 4 (.int().min(0), .int().positive()): the ±(2^53 − 1) half says nothing.
        val zod = json(
            """{"type":"object","properties":{"head":{"type":"integer","minimum":0,"maximum":9007199254740991},"depth":{"type":"integer","exclusiveMinimum":0,"maximum":9007199254740991,"description":"How many levels"},""" +
                """"n":{"type":"integer","minimum":-9007199254740991,"maximum":9007199254740991}}}""",
        )
        val props = StrictSchema.anthropic(zod)!!.getValue("properties").jsonObject
        assertEquals(json("""{"type":"integer","description":"Must be at least 0."}"""), props["head"])
        assertEquals(json("""{"type":"integer","description":"How many levels. Must be greater than 0."}"""), props["depth"])
        assertEquals(json("""{"type":"integer"}"""), props["n"])
        // Item counts: minItems 0 or 1 stays (supported); more, and maxItems, move. multipleOf moves.
        val arrays = json(
            """{"type":"object","properties":{"one":{"type":"array","items":{"type":"string"},"minItems":1},"two":{"type":"array","items":{"type":"string"},"minItems":2,"maxItems":5},""" +
                """"step":{"type":"number","multipleOf":0.5}},"required":["one"]}""",
        )
        val a = StrictSchema.anthropic(arrays)!!.getValue("properties").jsonObject
        assertEquals(json("""{"type":"array","items":{"type":"string"},"minItems":1}"""), a["one"])
        assertEquals(json("""{"type":"array","items":{"type":"string"},"description":"Must have at least 2 and at most 5 items."}"""), a["two"])
        assertEquals(json("""{"type":"number","description":"Must be a multiple of 0.5."}"""), a["step"])
        // A description that already says it isn't told twice (mcp-server-git's context_lines).
        val said = json("""{"type":"object","properties":{"context_lines":{"type":"integer","minimum":0,"description":"Number of context lines. Must be at least 0. Defaults to 3."}}}""")
        assertEquals(
            json("""{"type":"integer","description":"Number of context lines. Must be at least 0. Defaults to 3."}"""),
            StrictSchema.anthropic(said)!!.getValue("properties").jsonObject["context_lines"],
        )
        // A property or definition named like a keyword is a name, not a bound.
        val named = json("""{"type":"object","properties":{"minimum":{"type":"integer","maximum":3}},"required":["minimum"]}""")
        assertEquals(json("""{"type":"object","properties":{"minimum":{"type":"integer","description":"Must be at most 3."}},"required":["minimum"],"additionalProperties":false}"""), StrictSchema.anthropic(named))
        // OpenAI takes these bounds as they are (structured-outputs, "Supported properties").
        val openAi = json("""{"type":"object","properties":{"q":{"type":"string","minLength":1,"maxLength":5},"n":{"type":"integer","minimum":1}},"required":["q","n"]}""")
        assertEquals(json(openAi.toString().dropLast(1) + ""","additionalProperties":false}"""), StrictSchema.openAi(openAi))
    }
}
