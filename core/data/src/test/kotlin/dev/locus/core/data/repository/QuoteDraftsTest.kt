package dev.locus.core.data.repository

import dev.locus.core.model.QuoteOrigin
import dev.locus.core.model.QuotedPassage
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Each chat's waiting quotes (docs/design/quote-reply.md, "Drafts"), kept on disk per chat beside the draft's text. */
class QuoteDraftsTest {
    private val dir: File = Files.createTempDirectory("quote-drafts").toFile()
    private val chat = "0b5e6c1a-chat"

    private fun passage(id: String, text: String = "passage $id") = QuotedPassage(id, text, comment = "on $id", omittedChars = 7, origin = QuoteOrigin.LOCAL)

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun `quotes outlive the process, a fresh instance on the same folder reads them back whole`() {
        val drafts = QuoteDrafts(dir)
        drafts.set(chat, listOf(passage("a"), passage("b")))
        drafts.update("other-chat") { it + passage("c") }

        val restarted = QuoteDrafts(dir)
        assertEquals(listOf(passage("a"), passage("b")), restarted.get(chat))
        assertEquals(listOf(passage("c")), restarted.get("other-chat"))
        assertTrue(restarted.has(chat))

        restarted.clear(chat)
        assertFalse(QuoteDrafts(dir).has(chat))
        assertFalse(File(dir, "$chat.json").exists())
    }

    @Test
    fun `a temporary chat's quotes stay in memory`() {
        val drafts = QuoteDrafts(dir)
        drafts.set(chat, listOf(passage("a")), inMemory = true)
        drafts.update(chat, inMemory = true) { it + passage("b") }
        assertEquals(2, drafts.get(chat).size)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
        assertTrue(QuoteDrafts(dir).get(chat).isEmpty())
    }

    @Test
    fun `a damaged file holds no quotes and the others still load`() {
        dir.mkdirs()
        File(dir, "$chat.json").writeText("{not json")
        QuoteDrafts(dir).set("good", listOf(passage("g")))
        val drafts = QuoteDrafts(dir)
        assertTrue(drafts.get(chat).isEmpty())
        assertEquals(listOf(passage("g")), drafts.get("good"))
        // The next change replaces it.
        drafts.set(chat, listOf(passage("new")))
        assertEquals(listOf(passage("new")), QuoteDrafts(dir).get(chat))
    }

    @Test
    fun `a draft's key changes with its quotes, and is the text alone without them`() {
        assertEquals("text", QuoteDrafts.draftKey("text", emptyList()))
        assertNull(QuoteDrafts.draftKey(null, emptyList()))
        val key = QuoteDrafts.draftKey(null, listOf(passage("a")))
        assertTrue(!key.isNullOrBlank())
        assertTrue(key != QuoteDrafts.draftKey(null, listOf(passage("a"), passage("b"))))
    }
}
