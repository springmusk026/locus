package dev.locus.core.data.acp

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The naming rules for agent chats (docs/design/external-agents.md, "Titles"), and a turn's cost from the session's total. */
class AgentTitlesTest {
    private val said = ExternalTranscript().user("hi", 1).user("Fix the build\nmore detail", 2)

    @Test
    fun `a title Locus gave by itself may be replaced, the user's may not`() {
        assertTrue(AgentTitles.automatic("Claude Code", "Claude Code", said))
        assertTrue(AgentTitles.automatic(AgentTitles.NEW_CHAT, "Claude Code", said))
        assertTrue(AgentTitles.automatic("hi", "Claude Code", said))
        assertTrue(AgentTitles.automatic("Fix the build", "Claude Code", said))
        assertTrue(AgentTitles.automatic("Agent's own", "Claude Code", said.copy(titles = ExternalTitles(auto = "Agent's own", fromAgent = true))))
        assertTrue(AgentTitles.automatic(null, "Claude Code", said))
        assertFalse(AgentTitles.automatic("My build work", "Claude Code", said))
    }

    @Test
    fun `once titles are noted, a rename that repeats one of the user's messages is the user's`() {
        val noted = said.copy(titles = ExternalTitles(auto = "hi"))
        assertTrue(AgentTitles.automatic("hi", "Claude Code", noted))
        assertFalse(AgentTitles.automatic("Fix the build", "Claude Code", noted))
    }

    @Test
    fun `messages an agent replayed aren't the user's typed words`() {
        val replayed = ExternalTranscript().user("replayed with the agent's notes", 0).user("Typed here", 5)
        assertEquals(listOf("Typed here"), AgentTitles.typedTexts(replayed))
        assertEquals(2, AgentTitles.userTexts(replayed).size)
    }

    @Test
    fun `the user's words name the chat after the first real request`() {
        assertEquals("hi", AgentTitles.fromUserWords(listOf("hi")))
        assertNull(AgentTitles.fromUserWords(listOf("hi", "thanks")))
        assertEquals("Fix the build", AgentTitles.fromUserWords(listOf("hi", "Fix the build\nmore", "and the tests")))
        assertNull(AgentTitles.fromUserWords(emptyList()))
    }

    @Test
    fun `an agent's title is put on one line and cut at a word`() {
        assertEquals("Investigate OAuth timeout", AgentTitles.clean("  Investigate\nOAuth   timeout "))
        assertNull(AgentTitles.clean("   "))
        val long = "word ".repeat(30)
        assertTrue(AgentTitles.clean(long)!!.length <= 60)
        assertFalse(AgentTitles.clean(long)!!.endsWith(" "))
    }

    @Test
    fun `the helper's excerpt holds the user's messages only, the last few, each cut short`() {
        val excerpt = AgentTitles.userExcerpt(listOf("one", "two", "three", "four", "five", "x".repeat(900)))
        assertFalse("one" in excerpt)
        assertTrue(excerpt.startsWith("User: three"))
        assertTrue(excerpt.lines().all { it.isEmpty() || it.startsWith("User: ") })
        assertTrue(excerpt.length < 4 * 520)
    }

    @Test
    fun `a turn's cost is the change in the session's total`() {
        fun u(cost: Double?, currency: String? = "USD") = ExternalUsage(1, 2, cost, currency)
        assertEquals(0.25 to "USD", AgentTurns.costOf(u(0.5), u(0.75)))
        // A first report counts whole.
        assertEquals(0.75 to "USD", AgentTurns.costOf(null, u(0.75)))
        assertEquals(0.75 to "USD", AgentTurns.costOf(u(null), u(0.75)))
        // A new session: the total went down or changed currency.
        assertEquals(0.1 to "USD", AgentTurns.costOf(u(3.0), u(0.1)))
        assertEquals(2.0 to "EUR", AgentTurns.costOf(u(1.0), u(2.0, "EUR")))
        // Nothing reported, or nothing added.
        assertNull(AgentTurns.costOf(u(0.5), u(null)))
        assertNull(AgentTurns.costOf(u(0.5), u(0.5)))
    }
}
