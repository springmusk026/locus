package dev.locus.core.llm

import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Every call of a chat has its own id, whatever the provider sent (#521). */
class CallIdsTest {
    @Test
    fun `made-up ids differ from one reply to the next`() {
        assertNotEquals(CallIds.replyPrefix(), CallIds.replyPrefix())
        assertTrue(CallIds.replyPrefix().matches(Regex("call_[0-9a-f]{12}_")))
    }

    @Test
    fun `a server's id that the chat already used, or that repeats, is replaced, the rest kept`() {
        val history = listOf(Message("a", "c", Role.ASSISTANT, listOf(Part.ToolCall("call_0", "read_file", "{}")), 0))
        val calls = listOf(Part.ToolCall("call_0", "read_file", "{}"), Part.ToolCall("x1", "list_files", "{}"), Part.ToolCall("x1", "list_files", "{}"), Part.ToolCall("", "a", "{}"))
        val ids = CallIds.unique(calls, CallIds.used(history)).map { it.id }
        assertEquals("x1", ids[1])
        assertEquals(5, (ids + "call_0").toSet().size)
        assertTrue(ids.none { it.isBlank() })
    }

    @Test
    fun `ids that are already unique are kept as they are`() {
        val calls = listOf(Part.ToolCall("toolu_1", "a", "{}"), Part.ToolCall("toolu_2", "b", "{}"))
        assertEquals(calls, CallIds.unique(calls, setOf("toolu_0")))
    }

    @Test
    fun `on-device ids are nine letters or digits, different per reply (#587)`() {
        val a = CallIds.alnumReplyPrefix()
        val b = CallIds.alnumReplyPrefix()
        kotlin.test.assertNotEquals(a, b)
        val ids = (1..70).map { CallIds.alnumId(a, it) }
        ids.forEach { kotlin.test.assertTrue(Regex("^[a-zA-Z0-9]{9}$").matches(it), it) }
        kotlin.test.assertEquals(ids.size, ids.toSet().size)
    }
}
