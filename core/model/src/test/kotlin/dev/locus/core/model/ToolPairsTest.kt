package dev.locus.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Results pair with the call they answer, also where older chats reused one id in every step (#521). */
class ToolPairsTest {
    private fun call(id: String, callId: String, name: String) = Message(id, "c", Role.ASSISTANT, listOf(Part.ToolCall(callId, name, "{}")), 0)
    private fun result(id: String, callId: String, content: String) = Message(id, "c", Role.TOOL, listOf(Part.ToolResult(callId, "t", content)), 0)

    @Test
    fun `each step's call gets its own result when ids repeat`() {
        val messages = listOf(call("a1", "call_0", "read_file"), result("t1", "call_0", "first"), call("a2", "call_0", "read_file"), result("t2", "call_0", "second"))
        val results = ToolPairs.results(messages)
        assertEquals("first", results[ToolPairs.key("a1", "call_0")]?.content)
        assertEquals("second", results[ToolPairs.key("a2", "call_0")]?.content)
    }

    @Test
    fun `a later call with a used id and no result is unanswered`() {
        val messages = listOf(call("a1", "call_0", "read_file"), result("t1", "call_0", "first"), call("a2", "call_0", "write_file"))
        assertNull(ToolPairs.results(messages)[ToolPairs.key("a2", "call_0")])
        assertEquals(listOf("a2" to "write_file"), ToolPairs.unanswered(messages).map { (m, c) -> m.id to c.name })
    }
}
