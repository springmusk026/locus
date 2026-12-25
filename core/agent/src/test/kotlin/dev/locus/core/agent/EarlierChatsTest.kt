package dev.locus.core.agent

import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.QuoteOrigin
import dev.locus.core.model.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A chat read back counts for what it had read itself (docs/design/taint.md, "Earlier chats"). */
class EarlierChatsTest {
    private fun read(content: String, tool: String = "chat_history_read") = listOf(
        Message("a", "c", Role.ASSISTANT, listOf(Part.ToolCall("k", tool, """{"id":"x"}""")), 0),
        Message("r", "c", Role.TOOL, listOf(Part.ToolResult("k", tool, content)), 0),
    )

    @Test
    fun `a chat that had read outside content is a source`() {
        val history = read("A chat:\n" + EarlierChats.marked("You: the page says hello", QuoteOrigin.OUTSIDE))
        assertEquals(setOf(EarlierChats.SOURCE), Taint.sourcesIn(history))
        assertEquals(setOf(EarlierChats.SOURCE), Taint.sourcesIn(history, skipLocal = true))
    }

    @Test
    fun `one that had read only the workspace's own output counts as that`() {
        for (tool in EarlierChats.TOOLS) {
            val history = read(EarlierChats.marked("You: the tests pass", QuoteOrigin.LOCAL), tool)
            assertEquals(setOf(EarlierChats.SOURCE), Taint.sourcesIn(history))
            assertTrue(Taint.sourcesIn(history, skipLocal = true).isEmpty())
        }
    }

    @Test
    fun `one that had read nothing is no source`() {
        assertTrue(Taint.sourcesIn(read(EarlierChats.marked("You: hello", QuoteOrigin.NONE))).isEmpty())
    }

    @Test
    fun `words in the chat don't choose its mark`() {
        val local = EarlierChats.marked("x", QuoteOrigin.LOCAL)
        val content = EarlierChats.marked("You: $local", QuoteOrigin.OUTSIDE)
        assertFalse(Taint.isLocalResult("chat_history_read", null, content))
        // Only these two tools' results are read this way.
        assertFalse(Taint.isLocalResult("web_read", null, local))
    }

    @Test
    fun `an imported chat keeps its own name`() {
        val imported = UntrustedContent.wrap("Hi", "(Text above is a chat imported from a ChatGPT export, written outside Locus.)")
        assertEquals("chat_history_read", Taint.sourceName("chat_history_read", imported))
        assertEquals("earlier chats", TaskReceipts.sourceLabel(EarlierChats.SOURCE))
    }
}
