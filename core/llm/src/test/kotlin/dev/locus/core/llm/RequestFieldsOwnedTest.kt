package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.RequestFieldRules
import dev.locus.core.model.Role
import dev.locus.core.model.ToolSpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Every field an adapter writes is on the list of those an added field can't be ([RequestFieldRules], #898): read off the
 * bodies it builds, and off its source, so a new `put("…")` in a `buildBody` fails here until the list has it.
 */
class RequestFieldsOwnedTest {
    @BeforeTest
    @AfterTest
    fun forgetRefusals() = RejectedFields.clear()

    private val tool = ToolSpec("read_file", "Reads", JsonObject(mapOf("type" to JsonPrimitive("object"))))
    private val messages = listOf(Message("u1", "c", Role.USER, listOf(Part.Text("hi")), 0))
    private val requests = listOf(
        ChatRequest("", messages, emptyList()),
        ChatRequest("You are Locus.", messages, listOf(tool), cacheKey = "k", maxOutputTokens = 500, taskBudget = 50_000, deferredTools = listOf(tool.copy(name = "x_tool"))),
        ChatRequest("You are Locus.", messages, listOf(tool), cacheKey = "k", cache = false, oneOff = true, think = true),
    )

    private fun config(format: ApiFormat, base: String, model: String, effort: String) = ProviderConfig("p", "P", format, base, model, effort = effort, fast = true)

    private val hosts = listOf(
        Triple(ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", listOf("claude-opus-5-6", "claude-opus-5-5", "claude-haiku-4-5", "claude-sonnet-4-5")),
        Triple(ApiFormat.ANTHROPIC_MESSAGES, "https://gateway.example", listOf("claude-opus-5-5")),
        Triple(ApiFormat.ANTHROPIC_MESSAGES, "https://bedrock-runtime.us-east-1.amazonaws.com", listOf("anthropic.claude-opus-5-5")),
        Triple(ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", listOf("anthropic/claude-opus-5.5", "x/y")),
        Triple(ApiFormat.OPENAI_CHAT, "https://api.openai.com/v1", listOf("gpt-6")),
        Triple(ApiFormat.OPENAI_CHAT, "http://192.168.1.10:11434/v1", listOf("qwen3")),
        Triple(ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", listOf("gpt-6-sol", "gpt-6", "gpt-6.2", "gpt-4.1")),
        Triple(ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", listOf("gemini-4-neon", "gemini-2.5-flash-lite", "gemini-3.8-flash")),
    )

    private fun bodies(): List<Pair<ApiFormat, JsonObject>> = hosts.flatMap { (format, base, models) ->
        models.flatMap { model ->
            listOf("", "high").flatMap { effort ->
                val built = ChatModels.create(RecordingEngine(body = "").client, config(format, base, model, effort), "key")
                requests.map { format to assertNotNull(built.wireBody(it)) }
            }
        }
    }

    @Test
    fun `everything the adapters send is owned`() {
        val sent = bodies()
        assertEquals(RequestFieldRules.run { ApiFormat.entries.filter(::supports).toSet() }, sent.map { it.first }.toSet())
        for ((format, body) in sent) {
            for ((name, value) in body) {
                if (RequestFieldRules.shared(format, name)) {
                    (value as JsonObject).keys.forEach { assertNotNull(RequestFieldRules.owner(format, "$name.$it"), "$format writes $name.$it") }
                } else if (!RequestFieldRules.yields(format, name)) {
                    assertNotNull(RequestFieldRules.owner(format, name), "$format writes $name")
                }
            }
        }
    }

    /** What each `buildBody` names inside an owned field, by where it goes. */
    private val inside = mapOf(
        ApiFormat.ANTHROPIC_MESSAGES to mapOf(
            "effort" to "output_config.effort", "task_budget" to "output_config.task_budget",
            "type" to "output_config.task_budget", "total" to "output_config.task_budget",
            "edits" to "context_management", "trigger" to "context_management", "value" to "context_management",
        ),
        ApiFormat.OPENAI_CHAT to mapOf(
            "include_usage" to "stream_options.include_usage", "role" to "messages", "content" to "messages", "text" to "messages",
            "type" to "tools", "function" to "tools", "name" to "tools", "description" to "tools", "parameters" to "tools", "strict" to "tools",
            "effort" to "reasoning",
        ),
        ApiFormat.OPENAI_RESPONSES to mapOf("type" to "tools", "name" to "tools", "description" to "tools", "effort" to "reasoning", "summary" to "reasoning"),
        ApiFormat.GEMINI to mapOf(
            "parts" to "systemInstruction", "text" to "systemInstruction", "functionDeclarations" to "tools",
            "maxOutputTokens" to "generationConfig.maxOutputTokens", "thinkingConfig" to "generationConfig.thinkingConfig", "mode" to "cacheControl",
        ),
    )

    private val sources = mapOf(
        ApiFormat.ANTHROPIC_MESSAGES to "AnthropicChatModel",
        ApiFormat.OPENAI_CHAT to "OpenAiChatModel",
        ApiFormat.OPENAI_RESPONSES to "OpenAiResponsesModel",
        ApiFormat.GEMINI to "GeminiChatModel",
    )

    @Test
    fun `every field a buildBody names is known`() {
        for ((format, file) in sources) {
            val source = File("src/main/kotlin/dev/locus/core/llm/$file.kt").readText()
            val body = source.substringAfter("fun buildBody(").substringBefore("}.let { RequestFields.merge(it, fields) }")
            val names = Regex("""\bput(?:JsonObject|JsonArray)?\(\s*"(\w+)"""").findAll(body).map { it.groupValues[1] }.toSet()
            assertTrue(names.size > 5, "$file: the source wasn't read")
            for (name in names) {
                val known = RequestFieldRules.owner(format, name) != null || RequestFieldRules.shared(format, name) || RequestFieldRules.yields(format, name) ||
                    inside.getValue(format)[name]?.let { RequestFieldRules.owner(format, it) } != null
                assertTrue(known, "$file writes \"$name\": add it to RequestFieldRules, or to `inside` here if it goes in a field that is there")
            }
        }
    }
}
