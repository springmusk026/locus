package dev.locus.core.data.history

import dev.locus.core.agent.SecretScrubber
import dev.locus.core.agent.Taint
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.UntrustedContent
import dev.locus.core.database.ConversationEntity
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** chat_history_read with `query`: which entries it finds in one chat, how much of them it shows, and what still marks the chat. */
class ChatHistoryQueryTest {
    private var clock = 1_000L
    private val secret = "correct-horse-battery-staple"

    private companion object {
        const val NOTHING = "(no entry has these exact words"
    }

    private inner class Chat(scope: TestScope) {
        val repo = TestGraph(scope.backgroundScope).conversations
        var id = ""

        suspend fun open() = apply { id = repo.create(null).id }
        suspend fun user(text: String) = apply { repo.appendUserMessage(id, text) }
        suspend fun agent(vararg parts: Part) = apply { repo.append(Message("a${clock}", id, Role.ASSISTANT, parts.toList(), clock++)) }
        suspend fun agent(text: String) = agent(Part.Text(text))
        suspend fun ran(tool: String, output: String) = apply {
            val call = "k$clock"
            agent(Part.ToolCall(call, tool, "{}"))
            repo.append(Message("r$clock", id, Role.TOOL, listOf(Part.ToolResult(call, tool, output)), clock++))
        }

        suspend fun read(offset: Int, skip: Int, max: Int): String = ChatHistoryRead(repo) { SecretScrubber(listOf(secret)) }.execute(
            buildJsonObject { put("id", id); put("offset", offset); put("entry_offset", skip); put("max_chars", max); put("include_tool_results", true) },
        ).content

        suspend fun find(query: String, offset: Int? = null, max: Int? = null, results: Boolean = false): String =
            ChatHistoryRead(repo) { SecretScrubber(listOf(secret)) }.execute(
                buildJsonObject {
                    put("id", id)
                    put("query", query)
                    offset?.let { put("offset", it) }
                    max?.let { put("max_chars", it) }
                    if (results) put("include_tool_results", true)
                },
            ).content
    }

    /** The entry numbers [text] lists. */
    private fun numbers(text: String) = Regex("(?m)^#(\\d+) ").findAll(text).map { it.groupValues[1].toInt() }.toList()

    @Test
    fun `a query gives the matching entries with their numbers and what's around the words`() = runTest {
        val chat = Chat(this).open().user("Which port should the database use?").agent("5433, since 5432 is taken.")
            .user("Now the logo").agent("x ".repeat(400) + "The DATABASE listens on Port 5433. " + "y ".repeat(400)).user("Thanks")
        val found = chat.find("port database")
        assertEquals(listOf(0, 3), numbers(found), found)
        assertTrue("#0 User: Which port should the database use?" in found, found)
        assertTrue(Regex("#3 You: ….*The DATABASE listens on Port 5433\\..*…\n").containsMatchIn(found), found)
        assertTrue(found.lines().first { it.startsWith("#3 ") }.length < 450, found)
        assertTrue("(end of matches)" in found && "logo" !in found, found)
    }

    @Test
    fun `without an entry that has every word the closest ones come, and say so`() = runTest {
        val chat = Chat(this).open().user("the blue door").agent("a blue window").user("a red window")
        val found = chat.find("blue window frame")
        assertEquals(listOf(1), numbers(found), found)
        assertTrue("No entry has all 3 words; these have 2 of them." in found, found)
    }

    @Test
    fun `no match says so, and the labels of entries and summaries aren't matches`() = runTest {
        val chat = Chat(this).open().user("hello").agent("hi")
        chat.repo.append(Message("cp", chat.id, Role.USER, listOf(Part.Checkpoint("a kayak trip", 2)), clock++))
        for (q in listOf("kayak", "user", "summary", "#0")) {
            val found = chat.find(q)
            assertTrue(NOTHING in found && numbers(found).isEmpty(), found)
        }
        assertTrue("earlier ones do" in chat.find("hello", offset = 1))
        // A query without a word reads the chat as before.
        assertTrue("#0 User: hello" in chat.find(" \"\" "))
    }

    @Test
    fun `many matches are capped in number and size, and the next ones can be asked for`() = runTest {
        val chat = Chat(this).open()
        repeat(25) { chat.user("kayak $it " + "z".repeat(600)) }
        val first = chat.find("kayak")
        assertEquals((0..9).toList(), numbers(first), first)
        assertTrue("(15 more match: use the same query with offset 10)" in first, first)
        assertEquals((10..19).toList(), numbers(chat.find("kayak", offset = 10)))
        val last = chat.find("kayak", offset = 20)
        assertEquals((20..24).toList(), numbers(last))
        assertTrue("(end of matches)" in last, last)

        val small = chat.find("kayak", max = 1_000)
        assertEquals(listOf(0, 1), numbers(small), small)
        assertTrue("(23 more match: use the same query with offset 2)" in small, small)
    }

    @Test
    fun `a secret at either edge of a snippet leaves no part of itself, and can't be searched for`() = runTest {
        // Every place the secret can have at the snippet's two edges.
        for (gap in ChatQuery.BEFORE - secret.length..ChatQuery.BEFORE) {
            val chat = Chat(this).open().user("a ".repeat(200) + secret + "b".repeat(gap - 1) + " kayak")
            val found = chat.find("kayak")
            assertTrue("kayak" in found && "staple" !in found && "horse" !in found && "battery" !in found, found)
        }
        val after = ChatQuery.SNIPPET - ChatQuery.BEFORE
        for (gap in after - secret.length - 6..after - 6) {
            val chat = Chat(this).open().user("a ".repeat(200) + "kayak " + "b".repeat(gap) + " $secret " + "c ".repeat(200))
            val found = chat.find("kayak")
            assertTrue("kayak" in found && "correct" !in found && "horse" !in found, found)
        }
        assertTrue(NOTHING in Chat(this).open().user("it is $secret").find("battery-staple"))
    }

    @Test
    fun `an imported chat's matches stay marked as written outside Locus`() = runTest {
        val chat = Chat(this)
        chat.id = "imported-chatgpt-1"
        chat.repo.saveImported(ConversationEntity(chat.id, "Trip", null, "", 0, 0), emptyList(), replacing = false)
        chat.user("Kyoto in May")
        val found = chat.find("kyoto")
        assertTrue("imported from ChatGPT" in found.substringBefore(UntrustedContent.OPEN), found)
        assertTrue("Kyoto in May" in found.substringAfter(UntrustedContent.OPEN).substringBefore(UntrustedContent.CLOSE), found)
        assertTrue(Taint.isSource("chat_history_read", found) && !Taint.isLocalResult("chat_history_read", null, found))
        // Also when nothing matches: the title is shown.
        assertTrue(Taint.isSource("chat_history_read", chat.find("zebra")))
    }

    @Test
    fun `a chat that had read outside content stays marked though the matching entry is clean`() = runTest {
        val chat = Chat(this).open().user("my own kayak plans").ran("web_read", UntrustedContent.wrap("Paddles are long.", "(page)"))
        val found = chat.find("kayak")
        assertEquals(listOf(0), numbers(found), found)
        assertEquals("an earlier chat", Taint.sourceName("chat_history_read", found))
        assertFalse(Taint.isLocalResult("chat_history_read", null, found))
        assertFalse(UntrustedContent.isMarked(Chat(this).open().user("my own kayak plans").find("kayak")))
    }

    @Test
    fun `what tools returned is searched on request only, past where reading cuts it`() = runTest {
        val chat = Chat(this).open().user("check the log").ran("run_command", "line ".repeat(2_000) + "$secret kayak failed")
        val without = chat.find("kayak")
        assertTrue(NOTHING in without && "wasn't searched" in without, without)
        val with = chat.find("kayak", results = true)
        assertEquals(listOf(2), numbers(with), with)
        assertTrue("kayak failed" in with && "wasn't searched" !in with && "staple" !in with, with)
        assertTrue(Taint.isSource("chat_history_read", with))
    }

    @Test
    fun `what's found deep in a tool's output can be read the way the answer says`() = runTest {
        val chat = Chat(this).open().user("check the log").ran("run_command", "line ".repeat(8_000) + "kayak " + "failed ".repeat(200) + "at the pier")
        val found = chat.find("kayak", results = true)
        assertTrue("use its number as offset with include_tool_results, without query" in found, found)
        val skip = Regex("entry_offset (\\d+)").find(found)!!.groupValues[1].toInt()
        val read = chat.read(offset = 2, skip = skip, max = 2_000)
        assertTrue("kayak failed" in read && "at the pier" in read, read)
        // An entry further on is still cut, and says how to get the rest.
        assertTrue("more characters; offset 2 reads them]" in chat.read(offset = 0, skip = 0, max = 12_000))
        // One that a page holds needs no place to start at.
        assertFalse("entry_offset" in Chat(this).open().ran("run_command", "line ".repeat(1_500) + "kayak").find("kayak", results = true))
    }

    @Test
    fun `words are found whatever their accents, vowel marks and the punctuation around them`() = runTest {
        val cases = listOf(
            "cafe" to "Meet at the café", "CAFÉ" to "Meet at the cafe", "port?" to "Which port is it", "database: port" to "the port of the database",
            "مرحبا" to "مَرْحَبًا", "السعر،" to "السعر 300", "航班，价格？" to "价格是航班的 300", "ΟΔΟΣ" to "η οδός μου", "don’t" to "I don't know",
            "C++" to "written in C++", "a@b.c" to "mail a@b.c now", "v5.4." to "it is v5.4",
        )
        for ((query, text) in cases) {
            val found = chat(this, text).find(query)
            assertTrue(numbers(found) == listOf(0) && "No entry has all" !in found, "$query: $found")
        }
        assertTrue(NOTHING in chat(this, "written in C").find("C++"))
        // Accents and letters that become several don't move the part that's shown.
        val far = chat(this, "é한ﷺ ".repeat(300) + "the CAFÉ here " + "é한 ".repeat(300)).find("cafe")
        assertTrue("the CAFÉ here" in far, far)
    }

    @Test
    fun `a query with too many words says which were left out`() = runTest {
        val words = (1..14).map { "word${'a' + it}" }
        val found = chat(this, words.joinToString(" ")).find(words.joinToString(" "))
        assertTrue("Only the first ${ChatQuery.MAX_WORDS} words were looked for." in found && numbers(found) == listOf(0), found)
    }

    private suspend fun chat(scope: TestScope, text: String) = Chat(scope).open().user(text)

    @Test
    fun `a snippet never starts or ends with half an emoji`() = runTest {
        for (pad in 0..1) {
            val chat = Chat(this).open().user("z".repeat(pad) + "😀".repeat(300) + "kayak" + "😀".repeat(300))
            val snippet = chat.find("kayak").substringAfter("User: …").substringBefore("…\n")
            assertFalse(snippet.first().isLowSurrogate() || snippet.last().isHighSurrogate(), snippet)
        }
    }

    @Test
    fun `a chat that isn't there is refused with a query too`() = runTest {
        val chat = Chat(this)
        chat.id = "nope"
        assertFailsWith<ToolException> { chat.find("kayak") }
    }
}
