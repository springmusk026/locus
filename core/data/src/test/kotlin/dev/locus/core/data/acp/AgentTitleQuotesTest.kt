package dev.locus.core.data.acp

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A coding agent's chat named from a message that starts with quoted passages (docs/design/quote-reply.md). */
class AgentTitleQuotesTest {
    @Test
    fun `the quoted lines are the reply's, so the name comes from what follows them`() {
        val message = "> Use a mutex around the cache.\n>\n> Then retry.\n\nWhy not an actor instead?"
        assertEquals("Why not an actor instead?", AgentTitles.fromUserWords(listOf(message)))
        assertNull(AgentTitles.fromUserWords(listOf("> only a quote")))
    }
}
