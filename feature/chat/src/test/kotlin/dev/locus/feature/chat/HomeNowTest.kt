package dev.locus.feature.chat

import dev.locus.core.agent.tools.UserQuestion
import dev.locus.core.data.agent.WaitingKind
import dev.locus.core.data.needsyou.NeedsYouFeed
import dev.locus.core.data.needsyou.ResultItem
import dev.locus.core.data.needsyou.Waiting
import dev.locus.core.model.Conversation
import dev.locus.core.model.TaskRunOutcome
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/** Each job stands in one place on Home (docs/design/needs-you.md, "On Home"). */
class HomeNowTest {
    private fun row(id: String, running: Boolean = false, asks: Boolean = false, pinned: Boolean = false, title: String = id, provider: String = "", locked: Boolean = false) = ConversationRow(
        Conversation(id, title, null, "", 0, 0, pinned = pinned), running = running, needsApproval = asks, providerName = provider, locked = locked, redacted = locked,
    )

    private fun result(chat: String) = ResultItem("t-$chat", "News", TaskRunOutcome.DONE, "Rain.", null, 0, chat, eventTriggered = false, redacted = false)

    private fun ids(rows: List<ConversationRow>) = rows.map { it.conversation.id }

    @Test
    fun `a chat that waits, works or finished above isn't listed again below`() {
        val rows = listOf(row("asks", running = true, asks = true), row("works", running = true), row("done"), row("kept", pinned = true), row("old"))
        val chats = homeChats(rows, above = setOf("asks", "done"))
        assertEquals(listOf("works"), ids(chats.working))
        assertEquals(listOf("kept"), ids(chats.pinned))
        assertEquals(listOf("old"), ids(chats.recent))
    }

    @Test
    fun `a pinned chat at work is a tile, and back among the pinned once it's done`() {
        assertEquals(listOf("c"), ids(homeChats(listOf(row("c", running = true, pinned = true)), emptySet()).working))
        assertEquals(listOf("c"), ids(homeChats(listOf(row("c", pinned = true)), emptySet()).pinned))
    }

    @Test
    fun `chats that wait by their own state show only until Needs you lists them`() {
        val rows = listOf(row("a", asks = true, title = "Trip"), row("b", asks = true, title = "Secret", locked = true), row("c"))
        val waiting = homeWaiting(NeedsYouFeed(), listOf(WaitingEntry("a", WaitingKind.QUESTION, "Trip")), rows)
        assertEquals(listOf("a" to "Trip", "b" to null), waiting.map { it.chatId to it.title })
        val feed = NeedsYouFeed(waiting = listOf(Waiting.Question(UserQuestion("a", "q", "Which?"), "Trip", redacted = false, since = 1)))
        assertEquals(emptyList(), homeWaiting(feed, waiting, rows))
    }

    @Test
    fun `rows name the provider only when chats use more than one`() {
        assertFalse(namesProvider(listOf(row("a", provider = "Anthropic"), row("b", provider = "Anthropic"), row("c"))))
        assertTrue(namesProvider(listOf(row("a", provider = "Anthropic"), row("b", provider = "OpenRouter"))))
        // An agent's chat names its agent; it's no second provider.
        assertFalse(namesProvider(listOf(row("a", provider = "Anthropic"), row("b", provider = "x").copy(agent = RowAgent("codex", "Codex")))))
    }

    @Test
    fun `the last result read stays as a tile, but not beside a new one, nor a locked chat's`() {
        val latest = TaskResult("News", "Rain.", 0, chatId = "r")
        fun tiles(results: List<ResultItem> = emptyList(), rows: List<ConversationRow> = emptyList(), working: List<ConversationRow> = emptyList()) = homeTiles(working, results, latest, rows)
        assertEquals(listOf(HomeTile.Latest(latest, null)), tiles())
        assertEquals(listOf<HomeTile>(HomeTile.Latest(latest, row("r"))), tiles(rows = listOf(row("r"))))
        assertEquals(listOf<HomeTile>(HomeTile.Finished(result("n"))), tiles(results = listOf(result("n"))))
        assertEquals(emptyList(), tiles(rows = listOf(row("r", locked = true))))
        val again = row("r", running = true)
        assertEquals(listOf<HomeTile>(HomeTile.Working(again)), tiles(rows = listOf(again), working = listOf(again)))
    }
}
