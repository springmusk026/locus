package dev.locus.core.data.repository

import dev.locus.core.agent.tools.ChangeOwner
import dev.locus.core.agent.tools.FileChange
import dev.locus.core.agent.tools.FileReads
import dev.locus.core.agent.tools.LeftState
import dev.locus.core.agent.tools.TrashEntry
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.database.ConversationEntity
import dev.locus.core.testing.FakeDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Rewind here's files (docs/design/rewind.md): later turns put back newest first, a file changed since left alone. */
class RewindFilesTest {
    private val base: File = Files.createTempDirectory("locus").toFile()
    private val ws = Workspace(File(base, "workspace"), File(base, "trash"))
    private val db = FakeDatabase()
    private val reads = FileReads()
    private val repo = ChangeRepository(db.fileChangeDao, ws, reads, kotlinx.coroutines.Dispatchers.IO)

    @After
    fun cleanup() {
        base.deleteRecursively()
    }

    private suspend fun chat() = db.conversationDao.upsert(ConversationEntity("c", "Chat", null, "", 0, 0))

    private suspend fun edit(path: String, text: String, turn: String) {
        val file = ws.resolve(path)
        val before = if (file.exists()) ws.backup(file, TrashEntry.Reason.OVERWRITTEN) else null
        file.parentFile?.mkdirs()
        file.writeText(text)
        repo.record(FileChange(ChangeOwner("c", turn), "call", "write_file", path, before != null, before?.id))
    }

    private suspend fun delete(path: String, turn: String) {
        val entry = ws.trash(ws.resolve(path), TrashEntry.Reason.DELETED)
        repo.record(FileChange(ChangeOwner("c", turn), "call", "delete_path", path, true, entry.id))
    }

    @Test
    fun `later turns go back newest first, to before the oldest of them`() = runTest {
        chat()
        ws.resolve("a.txt").writeText("v0\n")
        edit("a.txt", "v1\n", "t1") // before the point: stays
        edit("a.txt", "v2\n", "t2")
        edit("a.txt", "v3\n", "t3")
        edit("new.txt", "made later\n", "t3")
        ws.resolve("gone.txt").writeText("keep me\n")
        delete("gone.txt", "t2")

        val plan = repo.rewindPlan("c", listOf("t2", "t3"))
        assertEquals(listOf("a.txt", "gone.txt", "new.txt"), plan.map { it.path })
        assertTrue(plan.all { it.state == RewindFile.State.RESTORE })
        assertEquals(TrackedChange.Kind.MODIFIED, plan[0].kind)
        assertEquals(TrackedChange.Kind.DELETED, plan[1].kind)
        assertEquals(TrackedChange.Kind.CREATED, plan[2].kind)
        // Nothing changed by looking.
        assertEquals("v3\n", ws.resolve("a.txt").readText())

        reads.record("c", ws.resolve("a.txt"))
        val outcome = repo.rewind("c", listOf("t2", "t3"))
        assertEquals(setOf("a.txt", "gone.txt", "new.txt"), outcome.restored.toSet())
        assertTrue(outcome.skipped.isEmpty())
        // t3 was undone before t2, so a.txt is as t1 left it, not as before t3.
        assertEquals("v1\n", ws.resolve("a.txt").readText())
        assertEquals("keep me\n", ws.resolve("gone.txt").readText())
        assertFalse(ws.resolve("new.txt").exists())
        assertEquals(FileReads.State.REVERTED, reads.state("c", ws.resolve("a.txt")))
        // The turn before the point keeps its change; the later ones show as undone.
        val rows = repo.observe("c").first()
        assertFalse(rows.single { it.turnId == "t1" }.undone)
        assertTrue(rows.filter { it.turnId != "t1" }.all { it.undone })
        // What was there is in the trash, so nothing is lost.
        assertTrue(ws.trashEntries().any { it.originalPath == "new.txt" })
    }

    @Test
    fun `a file changed outside Locus since is reported and never overwritten`() = runTest {
        chat()
        ws.resolve("a.txt").writeText("v0\n")
        ws.resolve("b.txt").writeText("b0\n")
        edit("a.txt", "v1\n", "t2")
        edit("b.txt", "b1\n", "t2")
        // The user (or a command) changes a.txt after the agent left it.
        ws.resolve("a.txt").writeText("mine\n")

        val plan = repo.rewindPlan("c", listOf("t2"))
        assertEquals(RewindFile.State.CHANGED_SINCE, plan.single { it.path == "a.txt" }.state)
        assertEquals(RewindFile.State.RESTORE, plan.single { it.path == "b.txt" }.state)

        val outcome = repo.rewind("c", listOf("t2"))
        assertEquals(listOf("b.txt"), outcome.restored)
        assertEquals(listOf("a.txt"), outcome.skipped.map { it.path })
        assertEquals("mine\n", ws.resolve("a.txt").readText())
        assertEquals("b0\n", ws.resolve("b.txt").readText())
        assertFalse(repo.observe("c").first().single { it.path == "a.txt" }.undone)
    }

    @Test
    fun `a new folder stays when the user changed a file in it, and a deleted one comes back`() = runTest {
        chat()
        ws.resolve("site").mkdirs()
        repo.record(FileChange(ChangeOwner("c", "t2"), "call", "copy_path", "site", false, null, isDirectory = true))
        edit("site/page.txt", "v1\n", "t2")
        ws.resolve("site/page.txt").writeText("mine\n")
        // Changed, then deleted with its folder: the folder is what goes back.
        ws.resolve("old").mkdirs()
        edit("old/a.txt", "v1\n", "t2")
        val entry = ws.trash(ws.resolve("old"), TrashEntry.Reason.DELETED)
        repo.record(FileChange(ChangeOwner("c", "t2"), "call", "delete_path", "old", true, entry.id, isDirectory = true, left = LeftState.Absent))

        val states = repo.rewindPlan("c", listOf("t2")).associate { it.path to it.state }
        assertEquals(RewindFile.State.CHANGED_SINCE, states["site/page.txt"])
        assertEquals(RewindFile.State.BLOCKED, states["site"])
        assertEquals(RewindFile.State.RESTORE, states["old"])
        assertEquals(listOf("old"), repo.rewind("c", listOf("t2")).restored)
        assertEquals("mine\n", ws.resolve("site/page.txt").readText())
        assertEquals("v1\n", ws.resolve("old/a.txt").readText())
    }

    @Test
    fun `a file that is a link now is left and reported, and the others go back`() = runTest {
        chat()
        ws.resolve("a.txt").writeText("v0\n")
        ws.resolve("b.txt").writeText("b0\n")
        edit("a.txt", "v1\n", "t2")
        edit("b.txt", "b1\n", "t2")
        edit("a.txt", "v2\n", "t3")
        val link = ws.resolve("a.txt").toPath()
        Files.delete(link)
        Files.createSymbolicLink(link, File(base, "nowhere").toPath())

        val plan = repo.rewindPlan("c", listOf("t2", "t3"))
        assertEquals(RewindFile.State.BLOCKED, plan.single { it.path == "a.txt" }.state)
        val outcome = repo.rewind("c", listOf("t2", "t3"))
        assertEquals(listOf("b.txt"), outcome.restored)
        assertEquals(listOf("a.txt" to RewindFile.State.BLOCKED), outcome.skipped.map { it.path to it.state })
        assertEquals("b0\n", ws.resolve("b.txt").readText())
        assertTrue(Files.isSymbolicLink(link))
    }

    @Test
    fun `a file that can't be put back after all is reported with the ones left`() = runTest {
        chat()
        ws.resolve("dir").mkdirs()
        ws.resolve("dir/gone.txt").writeText("keep\n")
        ws.resolve("b.txt").writeText("b0\n")
        delete("dir/gone.txt", "t2")
        edit("b.txt", "b1\n", "t2")
        ws.resolve("dir").delete()
        ws.resolve("dir").writeText("a file now\n")

        assertTrue(repo.rewindPlan("c", listOf("t2")).all { it.state == RewindFile.State.RESTORE })
        val outcome = repo.rewind("c", listOf("t2"))
        assertEquals(listOf("b.txt"), outcome.restored)
        assertEquals(listOf("dir/gone.txt" to RewindFile.State.BLOCKED), outcome.skipped.map { it.path to it.state })
    }

    @Test
    fun `a file whose older change can't be undone after a later one was isn't reported as left`() = runTest {
        chat()
        ws.resolve("dir").mkdirs()
        ws.resolve("dir/a.txt").writeText("v0\n")
        delete("dir/a.txt", "t2")
        edit("dir/a.txt", "v1\n", "t3")
        // Undoing t3 moves its file to the trash; t2's then has no kept copy to go back from.
        val first = db.fileChangeDao.turn("c", "t2").single()
        File(base, "trash/${first.beforeTrashId}/entry.json").writeText("{")

        val outcome = repo.rewind("c", listOf("t2", "t3"))
        assertEquals(listOf("dir/a.txt"), outcome.incomplete)
        assertTrue(outcome.restored.isEmpty() && outcome.skipped.isEmpty())
    }

    @Test
    fun `a file changed between the plan and the confirm is left alone`() = runTest {
        chat()
        ws.resolve("a.txt").writeText("v0\n")
        edit("a.txt", "v1\n", "t2")
        assertEquals(RewindFile.State.RESTORE, repo.rewindPlan("c", listOf("t2")).single().state)
        ws.resolve("a.txt").writeText("typed meanwhile\n")
        val outcome = repo.rewind("c", listOf("t2"))
        assertTrue(outcome.restored.isEmpty())
        assertEquals("typed meanwhile\n", ws.resolve("a.txt").readText())
    }

    @Test
    fun `a file whose earlier version left the trash can't be put back`() = runTest {
        chat()
        ws.resolve("a.txt").writeText("v0\n")
        edit("a.txt", "v1\n", "t2")
        ws.emptyTrash()
        assertEquals(RewindFile.State.GONE, repo.rewindPlan("c", listOf("t2")).single().state)
        assertEquals(RewindFile.State.GONE, repo.rewind("c", listOf("t2")).skipped.single().state)
        assertEquals("v1\n", ws.resolve("a.txt").readText())
    }
    // What the agent left (#857): another app saving the file before the change is recorded must not pass for the agent.

    /** [edit] where another app saves [theirs] between the tool's write and the record, as the tool's own record sees it. */
    private suspend fun editThenOther(path: String, text: String, theirs: String, turn: String, left: LeftState? = LeftState.of(text)) {
        val file = ws.resolve(path)
        val before = if (file.exists()) ws.backup(file, TrashEntry.Reason.OVERWRITTEN) else null
        file.parentFile?.mkdirs()
        file.writeText(text)
        file.writeText(theirs)
        repo.record(FileChange(ChangeOwner("c", turn), "call", "write_file", path, before != null, before?.id, left = left))
    }

    @Test
    fun `another app's save before the record is changed since, and its text is never shown as the agent's`() = runTest {
        chat()
        ws.resolve("a.txt").writeText("v0\n")
        ws.resolve("b.txt").writeText("b0\n")
        editThenOther("a.txt", "v1\n", "theirs\n", "t2")
        // Without the text the tool wrote, there's no diff rather than the other app's.
        editThenOther("b.txt", "b1\n", "theirs b\n", "t2", left = LeftState.Present(LeftState.of("b1\n").sha256))
        val trashed = ws.trashEntries().size

        val rows = repo.observe("c").first()
        val a = rows.single { it.path == "a.txt" }
        assertEquals("v1", a.diff!!.lines().single { it.startsWith("+") && !it.startsWith("+++") }.drop(1))
        assertFalse("theirs" in a.diff!!)
        val b = rows.single { it.path == "b.txt" }
        assertNull(b.diff)
        assertEquals(0, b.added)
        assertFalse(b.binary)
        assertTrue(repo.check(a.id).changedSince)
        assertTrue(repo.check(b.id).changedSince)

        val plan = repo.rewindPlan("c", listOf("t2"))
        assertTrue(plan.all { it.state == RewindFile.State.CHANGED_SINCE }, plan.toString())
        val outcome = repo.rewind("c", listOf("t2"))
        assertTrue(outcome.restored.isEmpty())
        assertEquals(listOf("a.txt", "b.txt"), outcome.skipped.map { it.path })
        assertEquals("theirs\n", ws.resolve("a.txt").readText())
        assertEquals("theirs b\n", ws.resolve("b.txt").readText())
        assertEquals(trashed, ws.trashEntries().size)
    }

    @Test
    fun `a deleted path another app made again before the record is left alone`() = runTest {
        chat()
        ws.resolve("gone.txt").writeText("keep me\n")
        val entry = ws.trash(ws.resolve("gone.txt"), TrashEntry.Reason.DELETED)
        ws.resolve("gone.txt").writeText("made again\n")
        repo.record(FileChange(ChangeOwner("c", "t2"), "call", "delete_path", "gone.txt", true, entry.id, left = LeftState.Absent))
        val trashed = ws.trashEntries().size

        val row = repo.observe("c").first().single()
        assertEquals(TrackedChange.Kind.DELETED, row.kind)
        assertTrue(repo.check(row.id).changedSince)
        val plan = repo.rewindPlan("c", listOf("t2")).single()
        assertEquals(RewindFile.State.CHANGED_SINCE, plan.state)
        assertEquals(TrackedChange.Kind.DELETED, plan.kind)
        assertEquals(listOf("gone.txt"), repo.rewind("c", listOf("t2")).skipped.map { it.path })
        assertEquals("made again\n", ws.resolve("gone.txt").readText())
        assertEquals(trashed, ws.trashEntries().size)
    }

    @Test
    fun `a created file another app saved before the record is left alone`() = runTest {
        chat()
        editThenOther("new.txt", "mine\n", "theirs\n", "t2")

        val plan = repo.rewindPlan("c", listOf("t2")).single()
        assertEquals(TrackedChange.Kind.CREATED, plan.kind)
        assertEquals(RewindFile.State.CHANGED_SINCE, plan.state)
        assertTrue(repo.rewind("c", listOf("t2")).restored.isEmpty())
        assertEquals("theirs\n", ws.resolve("new.txt").readText())
        assertTrue(ws.trashEntries().none { it.originalPath == "new.txt" })
    }

    @Test
    fun `a file created and removed by the agent stays untracked when another app made it again`() = runTest {
        chat()
        edit("new.txt", "mine\n", "t2")
        // The agent deletes it; another app saves its own new.txt before that's recorded.
        val entry = ws.trash(ws.resolve("new.txt"), TrashEntry.Reason.DELETED)
        ws.resolve("new.txt").writeText("theirs\n")
        repo.record(FileChange(ChangeOwner("c", "t2"), "call", "delete_path", "new.txt", true, entry.id, left = LeftState.Absent))

        assertTrue(repo.observe("c").first().isEmpty())
        assertTrue(repo.rewindPlan("c", listOf("t2")).isEmpty())
        repo.rewind("c", listOf("t2"))
        assertEquals("theirs\n", ws.resolve("new.txt").readText())
    }

    @Test
    fun `an edit as the agent left it records as before and is put back`() = runTest {
        chat()
        val repo = ChangeRepository(db.fileChangeDao, ws, reads, kotlinx.coroutines.Dispatchers.IO, ChangeHistory(File(base, "history")))
        ws.resolve("a.txt").writeText("one\ntwo\n")
        ws.resolve("b.txt").writeText("one\ntwo\n")
        for ((text, turn) in listOf("one\nthree\n" to "t2", "one\nthree\nfour\n" to "t2")) {
            // The same edits, one recorded with what the tool left and one read back as before.
            val a = ws.backup(ws.resolve("a.txt"), TrashEntry.Reason.OVERWRITTEN)
            ws.resolve("a.txt").writeText(text)
            repo.record(FileChange(ChangeOwner("c", turn), "call", "edit_file", "a.txt", true, a.id, left = LeftState.of(text)))
            val b = ws.backup(ws.resolve("b.txt"), TrashEntry.Reason.OVERWRITTEN)
            ws.resolve("b.txt").writeText(text)
            repo.record(FileChange(ChangeOwner("c", turn), "call", "edit_file", "b.txt", true, b.id))
        }
        val rows = repo.observe("c").first()
        val a = rows.single { it.path == "a.txt" }
        val b = rows.single { it.path == "b.txt" }
        assertEquals(b.diff!!.replace("b.txt", "a.txt"), a.diff)
        assertEquals(listOf(b.added, b.removed, b.kind), listOf(a.added, a.removed, a.kind))
        assertEquals(2, a.edits.size)
        assertEquals(b.edits.map { listOf(it.added, it.removed, it.outside, it.afterSha256, it.diff?.replace("b.txt", "a.txt")) },
            a.edits.map { listOf(it.added, it.removed, it.outside, it.afterSha256, it.diff) })
        assertFalse(repo.check(a.id).changedSince)

        assertEquals(RewindFile.State.RESTORE, repo.rewindPlan("c", listOf("t2")).single { it.path == "a.txt" }.state)
        assertTrue("a.txt" in repo.rewind("c", listOf("t2")).restored)
        assertEquals("one\ntwo\n", ws.resolve("a.txt").readText())
    }

    @Test
    fun `a helper's record that arrives after a later edit of the same turn doesn't make the agents' own version changed since`() = runTest {
        chat()
        ws.resolve("a.txt").writeText("v0\n")
        // Helper A writes and releases the file's lock; helper B edits it and records first; then A's record arrives.
        val a = ws.backup(ws.resolve("a.txt"), TrashEntry.Reason.OVERWRITTEN)
        ws.resolve("a.txt").writeText("A\n")
        val b = ws.backup(ws.resolve("a.txt"), TrashEntry.Reason.OVERWRITTEN)
        ws.resolve("a.txt").writeText("B\n")
        repo.record(FileChange(ChangeOwner("c", "t2"), "call-b", "edit_file", "a.txt", true, b.id, left = LeftState.of("B\n")))
        repo.record(FileChange(ChangeOwner("c", "t2"), "call-a", "write_file", "a.txt", true, a.id, left = LeftState.of("A\n")))

        assertFalse(repo.check(repo.observe("c").first().single().id).changedSince)
        assertEquals(RewindFile.State.RESTORE, repo.rewindPlan("c", listOf("t2")).single().state)
        assertEquals(listOf("a.txt"), repo.rewind("c", listOf("t2")).restored)
    }
}
