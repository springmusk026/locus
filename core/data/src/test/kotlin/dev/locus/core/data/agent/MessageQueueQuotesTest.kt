package dev.locus.core.data.agent

import dev.locus.core.agent.QuotedReplies
import dev.locus.core.model.ModeNote
import dev.locus.core.model.QuoteOrigin
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Queued messages keep the passages quoted with them (docs/design/quote-reply.md). */
class MessageQueueQuotesTest {
    private val dir: File = Files.createTempDirectory("queued-quotes").toFile()

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun `quotes are saved with a queued message, read back after a restart, and join as one result part`() {
        val quotes = listOf(QuotedReplies.passage("first passage", QuoteOrigin.OUTSIDE)!!, QuotedReplies.passage("second", QuoteOrigin.NONE)!!)
        MessageQueue(dir).add("chat", "[1] why", quotes = quotes)

        val restarted = MessageQueue(dir)
        restarted.load()
        val queued = restarted.get("chat").single()
        assertEquals(quotes, queued.quotes)

        val message = queued.toChatMessage("chat", planMode = false)
        assertEquals("[1] why", message.userText)
        assertTrue(ModeNote.hasQuotes(message))
        assertEquals(quotes.map { it.text to it.origin }, QuotedReplies.of(message).map { it.text to it.origin })
    }

    @Test
    fun `a queue written before quotes existed still reads, with none`() {
        dir.mkdirs()
        File(dir, "chat.json").writeText("""[{"id":"m1","text":"old message","createdAt":5}]""")
        val q = MessageQueue(dir)
        q.load()
        val queued = q.get("chat").single()
        assertEquals("old message", queued.text)
        assertNull(queued.quotes)
        assertTrue(!ModeNote.hasQuotes(queued.toChatMessage("chat", planMode = false)))
        // And one without quotes is written without the field.
        q.add("chat", "new")
        assertTrue("quotes" !in File(dir, "chat.json").readText())
    }
}
