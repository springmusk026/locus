package dev.locus.core.data.search

import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.model.Role
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Snippets for agent chats in search (docs/design/unified-agent-chats.md, "Search"): the best message, its words around the match. */
class TranscriptSnippetTest {
    private val items = listOf(
        ExternalItem.User("u0", "the gradle daemon died again", 100),
        ExternalItem.Tool("c1", AcpToolCall(id = "t", title = "gradle daemon restart")),
        ExternalItem.Agent("a2", "I **restarted** the Gradle daemon and the build passes now."),
        ExternalItem.User("u3", "thanks", 200),
    )

    @Test
    fun `the newest message with the most terms, its matches marked`() {
        val m = TranscriptSnippet.find(items, SearchQuery.parse("gradle daemon"), updatedAt = 999)!!
        assertEquals("a2", m.id)
        assertEquals(Role.ASSISTANT, m.role)
        // An agent's reply has no time of its own: the chat's last activity.
        assertEquals(999, m.createdAt)
        assertEquals("I restarted the Gradle daemon and the build passes now.", m.snippet.text)
        assertEquals(listOf("Gradle", "daemon"), m.snippet.matches.map { m.snippet.text.substring(it) })
    }

    @Test
    fun `words outside the basic plane and with accents are matched whole`() {
        // A Gothic letter pair is one word of two code points; the emoji is none.
        val gothic = "\uD800\uDF30\uD800\uDF31"
        val m = TranscriptSnippet.find(listOf(ExternalItem.User("u", "see \uD83D\uDE80$gothic, caf\u00e9!", 1)), SearchQuery.parse("$gothic cafe"), 0)!!
        assertEquals(listOf(gothic, "caf\u00e9"), m.snippet.matches.map { m.snippet.text.substring(it) })
    }

    @Test
    fun `an older message with more of the terms wins over a newer one with fewer`() {
        val m = TranscriptSnippet.find(items, SearchQuery.parse("daemon died"), updatedAt = 999)!!
        assertEquals("u0", m.id)
    }

    @Test
    fun `a term only the user wrote finds the user's message, with its time`() {
        val m = TranscriptSnippet.find(items, SearchQuery.parse("died"), updatedAt = 999)!!
        assertEquals("u0", m.id)
        assertEquals(Role.USER, m.role)
        assertEquals(100, m.createdAt)
    }

    @Test
    fun `prefixes match, tool calls don't, and nothing matching gives no snippet`() {
        assertEquals("a2", TranscriptSnippet.find(items, SearchQuery.parse("resta"), 0)!!.id)
        assertNull(TranscriptSnippet.find(listOf(items[1]), SearchQuery.parse("gradle"), 0))
        assertNull(TranscriptSnippet.find(items, SearchQuery.parse("lisbon"), 0))
        assertNull(TranscriptSnippet.find(items, SearchQuery.parse("x"), 0))
    }

    @Test
    fun `a long message is cut to the words around its first match`() {
        val long = (1..60).joinToString(" ") { "w$it" } + " needle " + (61..120).joinToString(" ") { "w$it" }
        val m = TranscriptSnippet.find(listOf(ExternalItem.Agent("a0", long)), SearchQuery.parse("needle"), 0, words = 10)!!
        assertTrue(m.snippet.text.startsWith("… w55"), m.snippet.text)
        assertTrue(m.snippet.text.endsWith(" …"), m.snippet.text)
        assertEquals(listOf("needle"), m.snippet.matches.map { m.snippet.text.substring(it) })
    }
}
