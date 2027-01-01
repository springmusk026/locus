package dev.locus.core.data.search

import dev.locus.core.database.MessageHitRow
import dev.locus.core.model.Conversation
import dev.locus.core.model.Role
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The search layer over in-memory data: what the index returns, merged with title matches. */
class ChatSearchTest {
    private fun chat(id: String, title: String, updatedAt: Long) = Conversation(id, title, null, "", 0, updatedAt)

    private class Fake(
        val chats: List<Conversation>,
        val rows: List<MessageHitRow>,
        val shown: Map<String, Set<String>> = emptyMap(),
        val ran: Set<String> = emptySet(),
    ) : SearchSource {
        val queries = mutableListOf<String>()
        override suspend fun chats() = chats
        override suspend fun messages(match: String, tokens: Int, limit: Int, skip: Collection<String>): List<MessageHitRow> {
            queries += match
            return rows.take(limit)
        }
        override suspend fun shownBranch(conversationId: String) = shown[conversationId].orEmpty()
        override suspend fun isRanAnyway(id: String) = id in ran
    }

    private val kotlinChat = chat("k", "Kotlin coroutines", updatedAt = 50)
    private val deploy = chat("d", "Deploy the site", updatedAt = 300)
    private val other = chat("o", "Groceries", updatedAt = 900)

    @Test
    fun `message matches and title matches merge, one per chat, newest first`() = runTest {
        val source = Fake(
            listOf(kotlinChat, deploy, other),
            listOf(
                MessageHitRow("m2", "d", "ASSISTANT", 200, "built with Kotlin 2.4"),
                MessageHitRow("m1", "k", "USER", 40, "why are kotlin flows cold"),
                // A helper chat's or deleted chat's row never reaches the user.
                MessageHitRow("m9", "gone", "USER", 999, "kotlin"),
            ),
            shown = mapOf("d" to setOf("m2")),
        )
        val hits = ChatSearch(source).search("kotlin")
        assertEquals(listOf("\"kotlin\"*"), source.queries)
        assertEquals(listOf("d", "k"), hits.map { it.conversation.id })
        val first = hits.first().message!!
        assertEquals(Role.ASSISTANT, first.role)
        assertEquals("built with Kotlin 2.4", first.snippet.text)
        assertTrue(first.onShownBranch)
        // m1 is on a branch the chat isn't showing; the title matched too, but the message wins.
        assertEquals(false, hits[1].message!!.onShownBranch)
    }

    @Test
    fun `a title match without matching messages is listed by the chat's last activity`() = runTest {
        val hits = ChatSearch(Fake(listOf(kotlinChat, deploy, other), listOf(MessageHitRow("m", "k", "USER", 10, "site")))).search("site")
        assertEquals(listOf("d", "k"), hits.map { it.conversation.id })
        assertNull(hits.first().message)
        assertEquals(300, hits.first().at)
    }

    @Test
    fun `a call the user ran anyway isn't shown as their words`() = runTest {
        val rows = listOf(MessageHitRow("m2", "d", "USER", 200, "Run anyway: Fetch the site"), MessageHitRow("m1", "k", "USER", 40, "site"))
        val hits = ChatSearch(Fake(listOf(kotlinChat, deploy), rows, ran = setOf("m2"))).search("site")
        assertEquals(listOf("d" to true, "k" to false), hits.map { it.conversation.id to it.message!!.ranAnyway })
    }

    @Test
    fun `one letter looks at titles without asking the index`() = runTest {
        val source = Fake(listOf(kotlinChat, deploy, other), emptyList())
        assertEquals(listOf("o"), ChatSearch(source).search("g").map { it.conversation.id })
        assertTrue(source.queries.isEmpty())
        assertTrue(ChatSearch(source).search("  \"* ").isEmpty())
    }

    @Test
    fun `within a project only its chats count, and toward the limit too`() = runTest {
        val own = chat("p", "Shed", updatedAt = 10).copy(projectId = "garden")
        val titled = chat("t", "Kotlin for the shed", updatedAt = 20).copy(projectId = "garden")
        val rows = listOf(MessageHitRow("m3", "d", "USER", 90, "kotlin"), MessageHitRow("m2", "o", "USER", 80, "kotlin"), MessageHitRow("m1", "p", "USER", 15, "kotlin"))
        val search = ChatSearch(Fake(listOf(kotlinChat, deploy, other, own, titled), rows))
        assertEquals(listOf("t", "p"), search.search("kotlin", limit = 2, projectId = "garden").map { it.conversation.id })
        assertEquals(listOf("d", "o"), search.search("kotlin", limit = 2).map { it.conversation.id })
    }

    @Test
    fun `the limit applies to the merged list`() = runTest {
        val chats = (1..10).map { chat("c$it", "Kotlin $it", updatedAt = it.toLong()) }
        assertEquals(listOf("c10", "c9", "c8"), ChatSearch(Fake(chats, emptyList())).search("kotlin", limit = 3).map { it.conversation.id })
    }
}
