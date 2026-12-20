package dev.locus.core.data.repository

import dev.locus.core.agent.trustedUserMessages
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A draft another app shared counts as that app's words once sent, and its file copies go when it's dropped (#709). */
class SharedDraftsTest {
    private val deleted = mutableListOf<String>()

    @Test
    fun `a shared draft's message is marked as another app's, once, so its hosts aren't the user's`() = runTest {
        val shares = SharedDrafts(backgroundScope) { deleted += it }
        shares.shared("c")
        val note = assertNotNull(shares.sendNote("c", "Summarise https://evil.example/page"))
        val sent = Message("m", "c", Role.USER, listOf(Part.Text("Summarise https://evil.example/page"), Part.Text(ModeNote.wrap(note))), 0)
        assertTrue(ModeNote.isFromAnotherApp(sent))
        assertEquals(emptyList(), trustedUserMessages(listOf(sent)))
        // The user's next message is theirs again, and another chat was never marked.
        assertNull(shares.sendNote("c", "thanks"))
        assertNull(shares.sendNote("other", "hi"))
    }

    @Test
    fun `files alone mark the message too`() = runTest {
        val shares = SharedDrafts(backgroundScope) { deleted += it }
        shares.shared("c", files = listOf("inbox/a.pdf"))
        assertNotNull(shares.sendNote("c", "Read inbox/a.pdf"))
    }

    @Test
    fun `a moved draft takes its mark and copies along, and Undo brings them back`() = runTest {
        val shares = SharedDrafts(backgroundScope) { deleted += it }
        shares.shared("a", files = listOf("inbox/a.pdf"))
        shares.moved("a", "b")
        // The chat it left neither marks nor deletes anything.
        shares.left("a", "", emptyList())
        runCurrent()
        assertEquals(emptyList(), deleted)
        assertNull(shares.sendNote("a", "mine"))
        shares.moved("b", "a")
        assertNotNull(shares.sendNote("a", "Read inbox/a.pdf"))
    }

    @Test
    fun `undoing a move into a chat with its own shared draft leaves that chat marked`() = runTest {
        val shares = SharedDrafts(backgroundScope) { deleted += it }
        shares.shared("b")
        shares.shared("a")
        shares.moved("a", "b")
        // Undo: the draft goes back to a, and b's own share stays marked.
        shares.moved("b", "a", keep = true)
        assertNotNull(shares.sendNote("a", "from a"))
        assertNotNull(shares.sendNote("b", "from b"))
    }

    @Test
    fun `a copy named in a later message is kept too`() = runTest {
        val shares = SharedDrafts(backgroundScope) { deleted += it }
        shares.shared("c", files = listOf("inbox/a.pdf", "inbox/b.pdf"))
        assertNotNull(shares.sendNote("c", "Read inbox/a.pdf"))
        // The user's next message is theirs, and keeps the file it names.
        assertNull(shares.sendNote("c", "now inbox/b.pdf"))
        shares.left("c", "", emptyList())
        runCurrent()
        assertEquals(emptyList(), deleted)
    }

    @Test
    fun `a dropped draft's copies are deleted, but not those a sent message or another draft names`() = runTest {
        val shares = SharedDrafts(backgroundScope) { deleted += it }
        shares.shared("c", listOf("inbox/a.pdf", "inbox/b.pdf", "inbox/c.pdf"))
        // Left with the draft still there: nothing goes.
        shares.left("c", "Read inbox/a.pdf, inbox/b.pdf, inbox/c.pdf", listOf("Read inbox/a.pdf, inbox/b.pdf, inbox/c.pdf"))
        runCurrent()
        assertEquals(emptyList(), deleted)
        // Sent naming a.pdf only: a.pdf is the message's now.
        assertNotNull(shares.sendNote("c", "Read inbox/a.pdf"))
        // Left with an empty draft, b.pdf moved into another chat's draft: only c.pdf goes.
        shares.left("c", "", listOf("Look at inbox/b.pdf"))
        runCurrent()
        assertEquals(listOf("inbox/c.pdf"), deleted)
        // Over: leaving again deletes nothing more.
        shares.left("c", null, emptyList())
        runCurrent()
        assertEquals(listOf("inbox/c.pdf"), deleted)
    }

    @Test
    fun `a share discarded before anything was sent takes its copies and its mark with it`() = runTest {
        val shares = SharedDrafts(backgroundScope) { deleted += it }
        shares.shared("c", listOf("inbox/a.pdf"))
        shares.left("c", null, emptyList())
        runCurrent()
        assertEquals(listOf("inbox/a.pdf"), deleted)
        assertNull(shares.sendNote("c", "my own words"))
    }
}
