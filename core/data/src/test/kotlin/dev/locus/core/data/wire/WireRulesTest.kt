package dev.locus.core.data.wire

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The test server refuses what the provider would ([WireFormat.problems]); without this, a rule that never fires would look like a pass. */
class WireRulesTest {
    private fun WireFormat.read(body: String, vararg headers: Pair<String, String> = arrayOf("authorization" to "Bearer k", "x-api-key" to "k", "anthropic-version" to "2023-06-01", "x-goog-api-key" to "k")) =
        problems(WireRequest("POST", "/", mapOf(*headers), body, connection = 1, at = 0))

    private fun assertRefused(about: String, problems: List<String>) = assertTrue(problems.any { about in it }, "$about in $problems")

    @Test
    fun `Chat Completions refuses an empty assistant turn, a result without its call and a call without its result`() {
        val chat = ChatCompletionsWire()
        fun body(vararg messages: String) = """{"model":"m","messages":[{"role":"user","content":"hi"},${messages.joinToString(",")}]}"""
        val details = """"reasoning_details":[{"type":"reasoning.text","text":"$THOUGHT","signature":"${WireFormat.SIGNATURE}"}]"""
        val call = """{"role":"assistant","content":null,"tool_calls":[{"id":"c1"}],$details}"""
        val result = """{"role":"tool","tool_call_id":"c1","content":"ok"}"""
        assertEquals(emptyList(), chat.read(body(call, result)))
        assertRefused("content is required", chat.read(body("""{"role":"assistant","content":null}""")))
        assertRefused("No result for call c1", chat.read(body(call, """{"role":"user","content":"and?"}""")))
        assertRefused("which no call asked for", chat.read(body(result)))
        assertRefused("reasoning_details", chat.read(body(call.replace(",$details", ""), result)))
        assertRefused("No API key", chat.read(body(call, result), "accept" to "*/*"))
    }

    @Test
    fun `Responses refuses an empty message, a result without its call, a call without its result and a call without its reasoning`() {
        val responses = ResponsesWire()
        fun body(vararg items: String) = """{"input":[${items.joinToString(",")}]}"""
        val thought = """{"type":"reasoning","encrypted_content":"${WireFormat.SIGNATURE}"}"""
        val call = """{"type":"function_call","call_id":"c1"}"""
        val result = """{"type":"function_call_output","call_id":"c1","output":"ok"}"""
        assertEquals(emptyList(), responses.read(body(thought, call, result)))
        assertRefused("needs role and content", responses.read(body("""{"type":"message","role":"assistant","content":[]}""")))
        assertRefused("No result for call c1", responses.read(body(thought, call)))
        assertRefused("which no call asked for", responses.read(body(result)))
        assertRefused("reasoning item", responses.read(body(call, result)))
    }

    @Test
    fun `Anthropic refuses empty text, results that don't follow their call and thinking that was changed`() {
        val anthropic = AnthropicWire()
        fun body(vararg messages: String) = """{"model":"m","max_tokens":1,"messages":[${messages.joinToString(",")}]}"""
        val hi = """{"role":"user","content":"hi"}"""
        val call = """{"role":"assistant","content":[{"type":"thinking","thinking":"$THOUGHT","signature":"${WireFormat.SIGNATURE}"},{"type":"tool_use","id":"c1"}]}"""
        val result = """{"type":"tool_result","tool_use_id":"c1"}"""
        val text = """{"type":"text","text":"ok"}"""
        assertEquals(emptyList(), anthropic.read(body(hi, call, """{"role":"user","content":[$result,$text]}""")))
        assertRefused("No result for call c1", anthropic.read(body(hi, call, """{"role":"user","content":[$text,$result]}""")))
        assertRefused("no tool_use before it", anthropic.read(body("""{"role":"user","content":[$result]}""")))
        assertRefused("which no call asked for", anthropic.read(body(hi, """{"role":"assistant","content":[$text]}""", """{"role":"user","content":[$result]}""")))
        assertRefused("must be non-empty", anthropic.read(body("""{"role":"user","content":[{"type":"text","text":""}]}""")))
        assertRefused("thinking block", anthropic.read(body(hi, call.replace(THOUGHT, "Edited."), """{"role":"user","content":[$result]}""")))
        assertRefused("not a tool use id", anthropic.read(body(hi, call.replace("c1", "f.x:0"), """{"role":"user","content":[${result.replace("c1", "f.x:0")}]}""")))
        assertRefused("max_tokens", anthropic.read("""{"model":"m","messages":[$hi]}"""))
        assertRefused("anthropic-version", anthropic.read(body(hi), "x-api-key" to "k"))
    }

    @Test
    fun `Gemini refuses other roles, a call without its result, a result without its call and a missing signature`() {
        val gemini = GeminiWireFormat()
        fun body(vararg contents: String) = """{"contents":[${contents.joinToString(",")}]}"""
        val hi = """{"role":"user","parts":[{"text":"hi"}]}"""
        val call = """{"role":"model","parts":[{"functionCall":{"id":"c1","name":"f"},"thoughtSignature":"${WireFormat.SIGNATURE}"}]}"""
        val result = """{"role":"user","parts":[{"functionResponse":{"id":"c1","name":"f"}}]}"""
        assertEquals(emptyList(), gemini.read(body(hi, call, result)))
        assertRefused("role must be", gemini.read(body(hi.replace("user", "assistant"))))
        assertRefused("No result for call c1", gemini.read(body(hi, call, hi)))
        assertRefused("which no call asked for", gemini.read(body(hi, """{"role":"model","parts":[{"text":"ok"}]}""", result)))
        assertRefused("missing a thought_signature", gemini.read(body(hi, call.replace("thoughtSignature", "other"), result)))
    }
}
