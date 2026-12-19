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
import kotlin.test.assertFalse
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

    private fun target(id: String, title: String = "Chat $id", project: String? = null, redacted: Boolean = false) =
        DraftTarget(id, if (redacted) "" else title, redacted, project, hasDraft = false)

    @Test
    fun `targets are every eligible chat, so search reaches older ones`() {
        // Whether a chat is running a turn doesn't matter (Conversation doesn't say): the draft just waits in its box.
        val chats = (1..45).map { chat("c$it", it.toLong()) }
        val targets = DraftMoves.targets(chats, from = "c1", lock = null, projects = emptyMap(), drafts = emptyMap())
        assertEquals(44, targets.size)
        assertEquals("c45", targets.first().id)
        assertEquals("c2", targets.last().id)
    }

    @Test
    fun `a blank query lists the newest 30, locked ones included`() {
        val all = (1..40).map { target("c$it") } + target("locked", redacted = true)
        val shown = DraftMoves.filter(all, "  ")
        assertEquals(DraftMoves.MAX_TARGETS, shown.size)
        assertEquals(all.take(DraftMoves.MAX_TARGETS), shown)
        assertEquals(listOf("locked"), DraftMoves.filter(listOf(target("locked", redacted = true)), "").map { it.id })
    }

    @Test
    fun `a query matches titles and projects in any case, never an unnamed locked chat`() {
        val all = listOf(
            target("soil", "Raised beds: SOIL mix"),
            target("vat", "Quarterly checklist", project = "Taxes 2026"),
            target("lisbon", "Trip to Lisbon"),
            target("locked", "Soil secrets", project = "Soil", redacted = true),
        )
        assertEquals(listOf("soil"), DraftMoves.filter(all, "soil").map { it.id })
        assertEquals(listOf("vat"), DraftMoves.filter(all, " taxes ").map { it.id })
        assertEquals(emptyList(), DraftMoves.filter(all, "locked chat").map { it.id })
        assertEquals(emptyList(), DraftMoves.filter(all, "nothing like it"))
    }

    @Test
    fun `more than 30 matches are capped, newest first`() {
        val all = (1..35).map { target("c$it", "Garden $it") } + target("other", "Taxes")
        val shown = DraftMoves.filter(all, "garden")
        assertEquals(DraftMoves.MAX_TARGETS, shown.size)
        assertEquals("c1", shown.first().id)
        assertEquals("c30", shown.last().id)
    }

    @Test
    fun `a move is recorded for Undo with the target's draft before it and the files both ways`() = runTest {
        val drafts = ChatDrafts(null)
        drafts.set("target", "already here")
        val placed = file.copy(path = "/w/projects/trip/inbox/plan.pdf")
        val mover = DraftMover(drafts, chats = { id -> chat(id, 1) }, create = { chat("fresh", 2) }, delete = {}, place = { _, _ -> placed })
        mover.move(from = "here", text = "look at this", attachments = listOf(file), to = "target")
        assertEquals(
            dev.locus.core.data.repository.DraftMoveRecord("here", "target", "look at this", listOf(placed), listOf(file), "already here", createdChat = false),
            drafts.moves.undoRecord("target"),
        )
        mover.move(from = "here", text = "start over", attachments = emptyList(), to = null)
        val made = drafts.moves.undoRecord("fresh")
        assertTrue(made!!.createdChat)
        assertNull(made.targetBefore)
        // A failed move records nothing.
        val failing = DraftMover(drafts, chats = { id -> chat(id, 1) }, create = { error("no") }, delete = {}, place = { _, _ -> throw IOException("disk full") })
        assertFailsWith<IOException> { failing.move("here", "x", listOf(file), "elsewhere") }
        assertNull(drafts.moves.undoRecord("elsewhere"))
    }

    @Test
    fun `Undo takes the moved text back out of the box`() {
        // Just the draft before plus the moved text: the draft before, exactly.
        assertEquals("mine  ", DraftMoves.withoutMoved(DraftMoves.merged("mine  ", "moved"), "mine  ", "moved"))
        assertEquals("", DraftMoves.withoutMoved("moved", null, "moved"))
        // Typed around since: only the moved text and the blank line joining it go.
        assertEquals("mine\n\nand more", DraftMoves.withoutMoved("mine\n\nmoved\n\nand more", "mine", "moved"))
        assertEquals("and more", DraftMoves.withoutMoved("moved\n\nand more", null, "moved"))
        assertEquals("mine, edited", DraftMoves.withoutMoved("mine, edited\n\nmoved", "mine", "moved"))
        // Edited away: the box stays as it is (the text goes back to its chat too, so it's in both, never in neither).
        assertEquals("mine\n\nmoved, but changed", DraftMoves.withoutMoved("mine\n\nmoved, but changed", "mine", "moved?"))
        // Files only: the box isn't touched.
        assertEquals("mine", DraftMoves.withoutMoved("mine", "mine", ""))
    }

    @Test
    fun `Undo takes the moved text out only as a whole block`() {
        // Typed straight on from the moved text: it's no longer a block of its own, so the box stays.
        assertEquals("mine\n\nCall Ana tomorrow", DraftMoves.withoutMoved("mine\n\nCall Ana tomorrow", "mine", "Call Ana"))
        assertEquals("Call Ana tomorrow", DraftMoves.withoutMoved("Call Ana tomorrow", null, "Call Ana"))
        // A short moved text inside a later word isn't touched.
        assertEquals("mine\n\nbanana", DraftMoves.withoutMoved("mine\n\nbanana", "mine", "a"))
        assertEquals("banana, edited", DraftMoves.withoutMoved("banana, edited\n\na", "banana", "a"))
        // Exactly as moved: the draft before comes back, exactly.
        assertEquals("banana ", DraftMoves.withoutMoved("banana\n\na", "banana ", "a"))
        // Where the move put it, right after the draft before, rather than a later copy.
        assertEquals("mine\n\nmoved", DraftMoves.withoutMoved("mine\n\nmoved\n\nmoved", "mine", "moved"))
        // The draft before edited: the last whole block that's the moved text goes.
        assertEquals("mine, edited\n\nmoved again", DraftMoves.withoutMoved("mine, edited\n\nmoved\n\nmoved again", "mine", "moved"))
    }

    @Test
    fun `a move from a temporary chat says so in its record`() = runTest {
        val drafts = ChatDrafts(null)
        val mover = DraftMover(
            drafts, chats = { id -> chat(id, 1).copy(hidden = id == "temp") }, create = { chat("fresh", 2) }, delete = {}, place = { a, _ -> a },
        )
        mover.move(from = "temp", text = "kept in memory", attachments = emptyList(), to = "target")
        assertTrue(drafts.moves.undoRecord("target")!!.fromTemporary)
        mover.move(from = "here", text = "on disk", attachments = emptyList(), to = "target")
        assertFalse(drafts.moves.undoRecord("target")!!.fromTemporary)
    }
}
