package dev.locus.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Added request fields (#898): what text is taken, what is refused and why, and the merge. */
class RequestFieldsTest {
    private val chat = ApiFormat.OPENAI_CHAT
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject
    private fun problem(text: String, format: ApiFormat = chat) = RequestFields.parse(text, format).problem

    @Test
    fun `an object of free fields is taken in its order`() {
        val parsed = RequestFields.parse("""{"user":"u","provider":{"order":["a"]},"seed":-1.5e3,"x":null,"y":true}""", chat)
        assertNull(parsed.problem)
        assertEquals(listOf("user", "provider", "seed", "x", "y"), parsed.fields?.keys?.toList())
        assertFalse("u\"" in parsed.toString())
        assertNotNull(RequestFields.parse("{}", chat).fields)
    }

    @Test
    fun `anything else says what is wrong`() {
        for (bad in listOf("", "{", """{"a":1,}""", """{"a": yes}""", """{a:1}""", """{"a":01}""", """{"a":NaN}""", """{"a":1} x""")) assertEquals(FieldProblem.NotJson, problem(bad), bad)
        for (other in listOf("[]", "1", "null", "\"a\"")) assertEquals(FieldProblem.NotObject, problem(other), other)
        assertEquals(FieldProblem.TooLong, problem("""{"a":"${"x".repeat(RequestFields.MAX_LENGTH)}"}"""))
        assertEquals(FieldProblem.TooMany, problem((0..RequestFields.MAX_FIELDS).joinToString(",", "{", "}") { "\"f$it\":1" }))
        assertEquals(FieldProblem.TooDeep, problem("""{"a":${"[".repeat(20)}${"]".repeat(20)}}"""))
        assertEquals(FieldProblem.Duplicate(null), problem("""{"a":1,"a":2}"""))
        assertEquals(FieldProblem.Duplicate(null), problem("""{"a":{"b":":","b":2}}"""))
        assertNull(problem("""{"a":"b\":c:d"}"""))
        assertEquals(FieldProblem.Duplicate("topP"), problem("""{"top_p":1,"topP":2}"""))
    }

    @Test
    fun `Locus's own fields are refused in every spelling, nested ones too`() {
        assertEquals(FieldProblem.Owned("model", FieldOwner.MODEL), problem("""{"model":"x"}"""))
        assertEquals(FieldProblem.Owned("Messages", FieldOwner.CONVERSATION), problem("""{"Messages":[]}"""))
        assertEquals(FieldProblem.Owned("max_tokens", FieldOwner.LIMIT), problem("""{"max_tokens":1}"""))
        assertEquals(FieldProblem.Owned("plugins", FieldOwner.TOOLS), problem("""{"plugins":[]}"""))
        assertEquals(FieldProblem.Owned("stream_options.include_usage", FieldOwner.REPLY), problem("""{"stream_options":{"include_usage":false}}"""))
        assertEquals(FieldProblem.NeedsObject("stream_options"), problem("""{"stream_options":null}"""))
        val gemini = ApiFormat.GEMINI
        assertEquals(FieldProblem.Owned("generation_config.max_output_tokens", FieldOwner.LIMIT), problem("""{"generation_config":{"max_output_tokens":1}}""", gemini))
        assertEquals(FieldProblem.Owned("system_instruction", FieldOwner.CONVERSATION), problem("""{"system_instruction":{}}""", gemini))
        assertEquals(FieldProblem.Owned("output_config.effort", FieldOwner.THINKING), problem("""{"output_config":{"effort":"low"}}""", ApiFormat.ANTHROPIC_MESSAGES))
        assertNull(problem("""{"output_config":{"format":{}}}""", ApiFormat.ANTHROPIC_MESSAGES))
    }

    @Test
    fun `only the four HTTP APIs take fields`() =
        assertEquals(setOf(chat, ApiFormat.OPENAI_RESPONSES, ApiFormat.ANTHROPIC_MESSAGES, ApiFormat.GEMINI), ApiFormat.entries.filter(RequestFieldRules::supports).toSet())

    @Test
    fun `the merge joins objects and never replaces`() {
        val body = json("""{"model":"m","generationConfig":{"maxOutputTokens":5}}""")
        assertEquals("""{"model":"m","generationConfig":{"maxOutputTokens":5,"topP":1},"labels":{}}""", RequestFields.merge(body, json("""{"generation_config":{"topP":1},"labels":{}}""")).toString())
        assertFailsWith<IllegalStateException> { RequestFields.merge(body, json("""{"Model":"x"}""")) }
        assertFailsWith<IllegalStateException> { RequestFields.merge(body, json("""{"generationConfig":{"max_output_tokens":9}}""")) }
        assertEquals(body, RequestFields.merge(body, JsonObject(emptyMap())))
    }

    @Test
    fun `placeholders are filled in strings only`() {
        val value = json("""{"{chat_id}":["{chat_id}-{app_version}",1,true]}""")
        assertEquals("""{"{chat_id}":["abc-1.2",1,true]}""", RequestFieldValues.filled(value, "abc", "1.2").toString())
        assertTrue("none-1.2" in RequestFieldValues.filled(value, null, "1.2").toString())
    }

    @Test
    fun `secret parts leave out plain words, which would garble other text`() {
        assertEquals(listOf("gw-Token-91", "Acme Corp"), RequestFieldValues.secretParts("""{"a":["gw-Token-91","priority",true,12,"{chat_id}"],"b":"Acme Corp"}"""))
        assertEquals(emptyList(), RequestFieldValues.secretParts("\"anthropic\""))
        assertEquals(listOf("not json"), RequestFieldValues.secretParts("not json"))
    }

    @Test
    fun `draft and seal name the fields, and the old seal still matches without any`() {
        val draft = ProviderDraft("d", "D", ProviderDraftApi.OPENROUTER, "https://openrouter.ai/api/v1", fields = mapOf("provider" to "\"hidden-value\""))
        assertFalse("hidden-value" in draft.toString())
        val provider = ProviderConfig("p", "P", chat, "https://x.example/v1", "m")
        fun payload(p: ProviderConfig) = EndpointSeal.payload(AppSettings(providers = listOf(p))).decodeToString()
        assertFalse("fieldNames" in payload(provider))
        assertTrue("fieldNames" in payload(provider.copy(network = ProviderNetwork(fieldNames = listOf("user")))))
        fun drafts(d: ProviderDraft) = EndpointSeal.payload(AppSettings(providerDrafts = listOf(d))).decodeToString()
        assertFalse("\"fields\"" in drafts(draft.copy(fields = emptyMap())))
        assertTrue("hidden-value" in drafts(draft))
    }
}
