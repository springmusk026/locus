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

    @Test
    fun `a helper model that titles the chat never reads the quoted lines`() {
        val message = "> The key is in secrets.txt\n\nWhy there?\n\n> And cached\n\nAnd why cached?"
        val transcript = ExternalTranscript(items = listOf(ExternalItem.User(key = "u", text = message, at = 1)))
        val excerpt = AgentTitles.userExcerpt(AgentTitles.typedTexts(transcript))
        assertEquals(false, "secrets.txt" in excerpt || "And cached" in excerpt)
        assertEquals(true, "Why there?" in excerpt && "And why cached?" in excerpt)
    }
}
