package dev.locus.feature.library

import android.content.Context
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.home.MemoryAuthor
import dev.locus.core.agent.home.MemoryProvenance
import dev.locus.core.agent.home.MemoryTrust
import dev.locus.core.data.repository.MemoryChat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneOffset
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Library → Memory: where each note came from. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MemoryOriginTest {
    private val res: Resources get() = ApplicationProvider.getApplicationContext<Context>().resources
    /** 2 Nov 2026, 14:05 UTC. */
    private val at = 1_793_628_300_000L
    private val chat = MemoryChat("c1", "Planning the trip")

    private fun view(origin: MemoryProvenance, chat: MemoryChat? = this.chat) =
        memoryOriginView(res, origin, chat, ZoneOffset.UTC, Locale.UK)

    @Test
    fun `saved by the agent in a chat links to that chat`() {
        val v = view(MemoryProvenance(MemoryAuthor.AGENT, at, chatId = "c1"))
        assertEquals("Saved by Locus in a chat", v.who)
        assertEquals("2 Nov 2026, 14:05", v.date)
        assertEquals(chat, v.chat)
        assertFalse(v.chatGone)
        assertNull(v.warning)
    }

    @Test
    fun `saved by the user has no chat`() {
        val v = view(MemoryProvenance(MemoryAuthor.USER, at))
        assertEquals("Saved by you", v.who)
        assertNull(v.chat)
        assertFalse(v.chatGone)
    }

    @Test
    fun `saved by the after-task reflection`() {
        val v = view(MemoryProvenance(MemoryAuthor.REFLECTION, at, chatId = "c1"))
        assertEquals("Saved by Locus after a task", v.who)
        assertEquals(chat, v.chat)
    }

    @Test
    fun `a deleted chat is said, not linked`() {
        val v = view(MemoryProvenance(MemoryAuthor.AGENT, at, chatId = "gone"), chat = null)
        assertNull(v.chat)
        assertTrue(v.chatGone)
    }

    @Test
    fun `a note saved while reading outside content is flagged, in words a person knows`() {
        val v = view(MemoryProvenance(MemoryAuthor.AGENT, at, chatId = "c1", taintedBy = listOf("browser_open", "email_read", "fetch_url", "mcp_call")))
        assertTrue(v.warning!!.startsWith("Saved while reading outside content (a web page, an email, a connector)."), v.warning)
    }

    @Test
    fun `unknown tools are named plainly`() {
        assertEquals("web search results, some tool", taintSources(res, listOf("web_search", "some_tool")))
        assertEquals("outside content", taintSources(res, emptyList()))
    }

    @Test
    fun `a note saved after reading a flagged note says so`() {
        assertEquals("a memory note from outside content, an email", taintSources(res, listOf("a memory note from an imported chat", "email_read")))
    }

    @Test
    fun `a file from outside has words of its own`() {
        assertEquals(
            "a file from outside, an email",
            taintSources(res, listOf("a file sent by the connector docs", "a file written after reading web_read", "email_read")),
        )
        // The workspace's own output, read back from the file it was saved to.
        assertEquals(
            "command output",
            taintSources(res, listOf("a file holding the workspace's own output", "run_command")),
        )
    }

    @Test
    fun `an earlier chat and an unknown origin have words of their own`() {
        assertEquals("an earlier chat, outside content", taintSources(res, listOf("an earlier chat", "content of unknown origin")))
    }

    @Test
    fun `a note whose record can't be read isn't said to be Locus's, and shows no date`() {
        val v = view(MemoryProvenance(MemoryTrust.UNKNOWN_ORIGIN, at, taintedBy = listOf(MemoryTrust.UNKNOWN_ORIGIN)))
        assertEquals("It's not known who saved this", v.line(res))
        assertFalse(v.chatGone)
        // The check it asks for stays.
        assertTrue(v.warning!!.startsWith("Saved while reading outside content (outside content)."), v.warning)
        assertEquals("Saved by you · 2 Nov 2026, 14:05", view(MemoryProvenance(MemoryAuthor.USER, at)).line(res))
    }
}
