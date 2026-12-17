package dev.locus.feature.chat

import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.model.AppLockSettings
import dev.locus.core.model.AppLockStatus
import dev.locus.core.model.Conversation
import dev.locus.core.model.ImportedChats
import dev.locus.core.model.Part
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** "Move draft to…" (docs/design/move-draft.md): which chats it offers, and what moves. */
class DraftMoveTest {
    private fun chat(id: String, updated: Long, projectId: String? = null, title: String = "Chat $id") =
        Conversation(id, title, "p", "", 0, updated, projectId = projectId)

    private val file = Part.Attachment("plan.pdf", "application/pdf", "/w/inbox/plan.pdf", "inbox/plan.pdf", 10)

    @Test
    fun `targets are the other chats a draft can go to, newest first, locked ones unnamed`() {
        val chats = listOf(
            chat("here", 50),
            chat("old", 10, projectId = "trip"),
            chat("new", 40),
            chat("locked", 30, title = "Salary talk"),
            chat("agent", 45).copy(agentType = Conversation.EXTERNAL_AGENT, hidden = true),
            chat(ImportedChats.chatId(dev.locus.core.model.ChatImportSource.CHATGPT, "abc"), 44),
        )
        val lock = AppLockStatus(settings = AppLockSettings(enabled = true, lockedChats = setOf("locked")), available = true)
        val targets = DraftMoves.targets(chats, from = "here", lock = lock, projects = mapOf("trip" to "Japan trip"), drafts = mapOf("new" to "half a thought"))
        assertEquals(listOf("new", "locked", "old"), targets.map { it.id })
        val locked = targets.single { it.id == "locked" }
        assertTrue(locked.redacted)
        assertEquals("", locked.title)
        assertEquals("Japan trip", targets.single { it.id == "old" }.project)
        assertTrue(targets.single { it.id == "new" }.hasDraft)
        // Locked, but this session is unlocked: named as everywhere else.
        val open = DraftMoves.targets(chats, "here", lock.copy(session = lock.session.copy(unlocked = true)), emptyMap(), emptyMap())
        assertEquals("Salary talk", open.single { it.id == "locked" }.title)
    }

    @Test
    fun `a moved draft goes after the target's own, never over it`() {
        assertEquals("moved", DraftMoves.merged(null, "moved"))
        assertEquals("moved", DraftMoves.merged("  ", "moved"))
        assertEquals("mine\n\nmoved", DraftMoves.merged("mine", "moved"))
    }

    @Test
    fun `text and attachments move to an existing chat`() = runTest {
        val drafts = ChatDrafts(null)
        drafts.set("target", "already here")
        val placed = file.copy(path = "/w/projects/trip/inbox/plan.pdf")
        val mover = DraftMover(drafts, chats = { id -> chat(id, 1) }, create = { error("no new chat") }, delete = {}, place = { _, _ -> placed })
        assertEquals("target", mover.move(from = "here", text = "look at this", attachments = listOf(file), to = "target"))
        assertEquals("already here\n\nlook at this", drafts.get("target"))
        // A composer open on the target adds what arrived; one opened later reads the draft and takes the files.
        assertEquals(dev.locus.core.data.repository.DraftArrival("look at this", listOf(placed)), drafts.take("target"))
    }

    @Test
    fun `a new chat is made in the draft's project`() = runTest {
        val drafts = ChatDrafts(null)
        var madeIn: String? = "none"
        val mover = DraftMover(
            drafts,
            chats = { id -> chat(id, 1, projectId = "trip") },
            create = { project -> madeIn = project; chat("fresh", 2, projectId = project) },
            delete = { error("nothing to delete") },
            place = { a, _ -> a },
        )
        assertEquals("fresh", mover.move("here", "start over", emptyList(), to = null))
        assertEquals("trip", madeIn)
        assertEquals("start over", drafts.get("fresh"))
    }

    @Test
    fun `when anything fails nothing moves`() = runTest {
        val drafts = ChatDrafts(null)
        drafts.set("here", "keep me")
        val mover = DraftMover(drafts, chats = { id -> chat(id, 1) }, create = { error("no") }, delete = { error("nothing made") }, place = { _, _ -> throw IOException("disk full") })
        assertFailsWith<IOException> { mover.move("here", "keep me", listOf(file), "target") }
        assertNull(drafts.get("target"))
        assertNull(drafts.take("target"))
        assertEquals("keep me", drafts.get("here"))
        // A chat that's gone, or the draft's own chat, is refused.
        assertFailsWith<DraftTargetGone> { DraftMover(drafts, chats = { null }, create = { error("no") }, delete = {}, place = { a, _ -> a }).move("here", "x", emptyList(), "gone") }
        assertFailsWith<IllegalArgumentException> { mover.move("here", "x", emptyList(), "here") }
    }

    @Test
    fun `a new chat made for a move that fails is deleted again`() = runTest {
        val drafts = ChatDrafts(null)
        val deleted = mutableListOf<String>()
        val mover = DraftMover(
            drafts,
            chats = { id -> chat(id, 1) },
            create = { chat("fresh", 2) },
            delete = { deleted += it },
            place = { _, _ -> throw IOException("disk full") },
        )
        assertFailsWith<IOException> { mover.move("here", "keep me", listOf(file), to = null) }
        assertEquals(listOf("fresh"), deleted)
        assertNull(drafts.get("fresh"))
    }
}
