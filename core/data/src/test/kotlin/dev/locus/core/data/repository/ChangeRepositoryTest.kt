package dev.locus.core.data.repository

import dev.locus.core.agent.tools.ChangeOwner
import dev.locus.core.agent.tools.FileChange
import dev.locus.core.agent.tools.FileReads
import dev.locus.core.agent.tools.TrashEntry
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.database.ConversationEntity
import dev.locus.core.database.FileChangeDao
import dev.locus.core.database.FileChangeEntity
import dev.locus.core.database.TurnSize
import dev.locus.core.testing.FakeDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Recording, aggregating per turn, undo (including after later changes) and the storage caps. */
class ChangeRepositoryTest {
    private val base: File = Files.createTempDirectory("locus").toFile()
    private val ws = Workspace(File(base, "workspace"), File(base, "trash"))
    private val db = FakeDatabase()
    private val reads = FileReads()

    /** How many times the whole-table diff sum ran. */
    private var sums = 0
    private val dao = object : FileChangeDao by db.fileChangeDao {
        override suspend fun turnSizesOldestFirst(): List<TurnSize> {
            sums++
            return db.fileChangeDao.turnSizesOldestFirst()
        }
    }
    private val repo = ChangeRepository(dao, ws, reads, kotlinx.coroutines.Dispatchers.IO)

    @After
    fun cleanup() {
        base.deleteRecursively()
    }

    private suspend fun chat(id: String) = db.conversationDao.upsert(ConversationEntity(id, "Chat", null, "", 0, 0))

    /** Edits [path] as the edit tools do (a trash copy, then the new text), and records it for [turn]. */
    private suspend fun edit(path: String, text: String, turn: String, chat: String = "c") {
        val file = ws.resolve(path)
        val before = if (file.exists()) ws.backup(file, TrashEntry.Reason.OVERWRITTEN) else null
        file.parentFile?.mkdirs()
        file.writeText(text)
        repo.record(FileChange(ChangeOwner(chat, turn), "call", "write_file", path, before != null, before?.id))
    }

    private suspend fun changes(chat: String = "c") = repo.observe(chat).first()

    @Test
    fun `several edits to a file in one turn are one row, diffed from before the first`() = runTest {
        chat("c")
        ws.resolve("a.txt").writeText("one\ntwo\n")
        edit("a.txt", "one\n2\n", "t1")
        edit("a.txt", "1\n2\n", "t1")
        val row = changes().single()
        assertEquals(TrackedChange.Kind.MODIFIED, row.kind)
        assertEquals(2 to 2, row.added to row.removed)
        assertEquals("--- a/a.txt\n+++ b/a.txt\n@@ -1,2 +1,2 @@\n-one\n-two\n+1\n+2\n", row.diff)

        // Undo goes back to before the turn's first edit, and the chat must read the file again.
        reads.record("c", ws.resolve("a.txt"))
        assertEquals(UndoOutcome(restored = listOf("a.txt")), repo.undo(listOf(row.id)))
        assertEquals("one\ntwo\n", ws.resolve("a.txt").readText())
        assertEquals(FileReads.State.REVERTED, reads.state("c", ws.resolve("a.txt")))
        assertTrue(changes().single().undone)
        // A second undo does nothing.
        assertEquals(UndoOutcome(), repo.undo(listOf(row.id)))
    }

    @Test
    fun `a file created in a turn is removed by undo, into the trash`() = runTest {
        chat("c")
        edit("new.txt", "hello\n", "t1")
        val row = changes().single()
        assertEquals(TrackedChange.Kind.CREATED, row.kind)
        assertEquals("--- /dev/null\n+++ b/new.txt\n@@ -0,0 +1 @@\n+hello\n", row.diff)
        repo.undo(listOf(row.id))
        assertFalse(ws.resolve("new.txt").exists())
        assertEquals("hello\n", ws.trashPayload(ws.trashEntries().single { it.originalPath == "new.txt" }.id)!!.readText())
    }

    @Test
    fun `created and removed in the same turn leaves nothing to show`() = runTest {
        chat("c")
        edit("tmp.txt", "x", "t1")
        val entry = ws.trash(ws.resolve("tmp.txt"), TrashEntry.Reason.DELETED)
        repo.record(FileChange(ChangeOwner("c", "t1"), "call", "delete_path", "tmp.txt", true, entry.id))
        assertTrue(changes().isEmpty())
    }

    @Test
    fun `a deleted file comes back on undo`() = runTest {
        chat("c")
        ws.resolve("keep.txt").writeText("precious\n")
        val entry = ws.trash(ws.resolve("keep.txt"), TrashEntry.Reason.DELETED)
        repo.record(FileChange(ChangeOwner("c", "t1"), "call", "delete_path", "keep.txt", true, entry.id))
        val row = changes().single()
        assertEquals(TrackedChange.Kind.DELETED, row.kind)
        assertEquals(0 to 1, row.added to row.removed)
        repo.undo(listOf(row.id))
        assertEquals("precious\n", ws.resolve("keep.txt").readText())
    }

    @Test
    fun `changed since is detected, and undoing an older turn still works`() = runTest {
        chat("c")
        ws.resolve("a.txt").writeText("v0\n")
        edit("a.txt", "v1\n", "t1")
        val first = changes().single()
        assertFalse(repo.check(first.id).changedSince)
        // A later turn changes it again.
        edit("a.txt", "v2\n", "t2")
        assertTrue(repo.check(first.id).changedSince)
        val second = changes().single { it.turnId == "t2" }
        assertFalse(repo.check(second.id).changedSince)
        // So does the user, outside any tool.
        ws.resolve("a.txt").writeText("mine\n")
        assertTrue(repo.check(second.id).changedSince)
        assertTrue(repo.checkTurn("c", "t1").changedSince)

        repo.undo(listOf(first.id))
        assertEquals("v0\n", ws.resolve("a.txt").readText())
        // The newer versions are in the trash.
        assertTrue(ws.trashEntries().any { it.reason == TrashEntry.Reason.MOVED_OVER && ws.trashPayload(it.id)!!.readText() == "mine\n" })
    }

    @Test
    fun `when the trash copy is gone, undo is refused and says why`() = runTest {
        chat("c")
        ws.resolve("a.txt").writeText("v0\n")
        edit("a.txt", "v1\n", "t1")
        val row = changes().single()
        assertTrue(row.canUndo)
        ws.trashEntries().forEach { ws.purgeTrash(it.id) }
        assertFalse(changes().single().canUndo)
        assertEquals(UndoBlock.TRASH_GONE, repo.check(row.id).blocked)
        assertEquals(UndoOutcome(failed = listOf("a.txt")), repo.undo(listOf(row.id)))
        assertEquals("v1\n", ws.resolve("a.txt").readText())
    }

    /** A turn that changed good.txt, [path] and new.txt, in that order. */
    private suspend fun turnWith(path: String) {
        chat("c")
        listOf("good.txt", path).forEach { ws.resolve(it).apply { parentFile?.mkdirs() }.writeText("v0\n") }
        edit("good.txt", "v1\n", "t1")
        edit(path, "v1\n", "t1")
        edit("new.txt", "v1\n", "t1")
    }

    /** Undo all leaves [path] and says so; the turn's other files go back. */
    private suspend fun assertOnlyThisStays(path: String) {
        assertEquals(UndoBlock.UNREADABLE, repo.check(changes().single { it.path == path }.id).blocked)
        // The turn can still be undone: not every file is in the way.
        assertNull(repo.checkTurn("c", "t1").blocked)
        val outcome = repo.undoTurn("c", "t1")
        assertEquals(setOf("good.txt", "new.txt"), outcome.restored.toSet())
        assertEquals(listOf(path), outcome.failed)
        assertEquals("v0\n", ws.resolve("good.txt").readText())
        assertFalse(ws.resolve("new.txt").exists())
        assertEquals(listOf(path), changes().filterNot { it.undone }.map { it.path })
    }

    @Test
    fun `a file that can't be read stays, and the turn's others go back`() = runTest {
        turnWith("locked.txt")
        val locked = ws.resolve("locked.txt")
        org.junit.Assume.assumeTrue(locked.setReadable(false) && !locked.canRead())
        assertOnlyThisStays("locked.txt")
        locked.setReadable(true)
        assertEquals("v1\n", locked.readText())
    }

    @Test
    fun `a path that is a link now stays, wherever the link leads`() = runTest {
        val outside = File(base, "outside.txt").apply { writeText("v1\n") }
        turnWith("a.txt")
        val inside = ws.resolve("other.txt").apply { writeText("v1\n") }
        val link = ws.resolve("a.txt").toPath()
        for (target in listOf(File(base, "nowhere"), outside, inside)) {
            Files.delete(link)
            Files.createSymbolicLink(link, target.toPath())
            assertEquals(UndoBlock.UNREADABLE, repo.check(changes().single { it.path == "a.txt" }.id).blocked, target.name)
        }
        assertOnlyThisStays("a.txt")
        assertEquals("v1\n", outside.readText())
        assertEquals("v1\n", inside.readText())
        assertTrue(Files.isSymbolicLink(link))
    }

    @Test
    fun `an undo that fails on the way leaves the file as it was, and the turn's others go back`() = runTest {
        turnWith("dir/a.txt")
        // The folder it was in is a file now, so there's nowhere to put it.
        ws.resolve("dir").deleteRecursively()
        ws.resolve("dir").writeText("mine\n")
        val outcome = repo.undoTurn("c", "t1")
        assertEquals(listOf("dir/a.txt"), outcome.failed)
        assertEquals(setOf("good.txt", "new.txt"), outcome.restored.toSet())
        assertEquals("mine\n", ws.resolve("dir").readText())
        // Its earlier version is still there to put back by hand.
        assertTrue(changes().single { it.path == "dir/a.txt" }.canUndo)
    }

    /** A turn that copied template/ to site/ and then changed site/page.txt, which is a link now. */
    private suspend fun folderWithAFileLeft() {
        chat("c")
        ws.resolve("site").mkdirs()
        ws.resolve("site/page.txt").writeText("v0\n")
        repo.record(FileChange(ChangeOwner("c", "t1"), "call", "copy_path", "site", false, null, isDirectory = true))
        edit("site/page.txt", "v1\n", "t1")
        edit("sitemap.txt", "v1\n", "t1")
        val page = ws.resolve("site/page.txt").toPath()
        Files.delete(page)
        Files.createSymbolicLink(page, File(base, "nowhere").toPath())
    }

    @Test
    fun `a new folder stays when a file in it can't be undone`() = runTest {
        folderWithAFileLeft()
        val outcome = repo.undoTurn("c", "t1")
        assertEquals(listOf("sitemap.txt"), outcome.restored)
        assertEquals(listOf("site/page.txt", "site"), outcome.failed)
        assertTrue(Files.isSymbolicLink(File(ws.base, "site/page.txt").toPath()))

        val plan = repo.rewindPlan("c", listOf("t1"))
        assertEquals(listOf("site", "site/page.txt").associateWith { RewindFile.State.BLOCKED }, plan.associate { it.path to it.state })
        assertTrue(repo.rewind("c", listOf("t1")).restored.isEmpty())
        assertTrue(ws.resolve("site").isDirectory)
    }

    @Test
    fun `undo all goes back through moves in reverse`() = runTest {
        chat("c")
        ws.resolve("from.txt").writeText("moving\n")
        val kept = ws.backup(ws.resolve("from.txt"), TrashEntry.Reason.MOVED_AWAY)
        ws.resolve("from.txt").renameTo(ws.resolve("to.txt"))
        repo.record(FileChange(ChangeOwner("c", "t1"), "call", "move_path", "from.txt", true, kept.id))
        repo.record(FileChange(ChangeOwner("c", "t1"), "call", "move_path", "to.txt", false, null))
        assertEquals(setOf(TrackedChange.Kind.DELETED, TrackedChange.Kind.CREATED), changes().map { it.kind }.toSet())
        repo.undoTurn("c", "t1")
        assertEquals("moving\n", ws.resolve("from.txt").readText())
        assertFalse(ws.resolve("to.txt").exists())
    }

    @Test
    fun `each chat keeps its latest turns, and the oldest go first`() = runTest {
        chat("c")
        chat("other")
        edit("other.txt", "x\n", "o1", chat = "other")
        repeat(ChangeRepository.MAX_TURNS_PER_CHAT + 3) { i -> edit("f$i.txt", "$i\n", "t$i") }
        val kept = changes().map { it.turnId }
        assertEquals(ChangeRepository.MAX_TURNS_PER_CHAT, kept.size)
        assertEquals((3 until ChangeRepository.MAX_TURNS_PER_CHAT + 3).map { "t$it" }, kept)
        // Other chats keep theirs.
        assertEquals(1, changes("other").size)
        // The files themselves are untouched; only the records go.
        assertTrue(ws.resolve("f0.txt").exists())
    }

    @Test
    fun `diff text overall is capped, newest turn always kept`() = runTest {
        chat("c")
        // About 180k characters of diff per file (under the per-file cap), six files a turn: eight turns pass 8M.
        val big = (1..7_000).joinToString("\n", postfix = "\n") { "line $it with some text" }
        repeat(8) { i -> repeat(6) { f -> edit("big$i-$f.txt", big, "t$i") } }
        val kept = changes()
        assertTrue(kept.sumOf { it.diff?.length ?: 0 } <= ChangeRepository.MAX_DIFF_CHARS, "${kept.sumOf { it.diff?.length ?: 0 }}")
        assertEquals("t7", kept.last().turnId)
        assertNull(kept.firstOrNull { it.turnId == "t0" })
    }

    @Test
    fun `deleting a chat deletes its changes`() = runTest {
        chat("c")
        edit("a.txt", "x\n", "t1")
        db.conversationDao.delete("c")
        assertTrue(db.fileChangeRows.isEmpty())
    }

    /** A row as an earlier session left it, with [chars] of diff text. */
    private suspend fun stored(chat: String, turn: String, chars: Int) = db.fileChangeDao.insert(
        FileChangeEntity(
            conversationId = chat, turnId = turn, path = "p.txt", callId = "k", toolName = "write_file", existedBefore = false,
            beforeTrashId = null, isDirectory = false, afterSha256 = null, afterExists = true, added = 1, removed = 0,
            diff = "x".repeat(chars), binary = false, createdAt = 0, updatedAt = 0,
        ),
    )

    @Test
    fun `recording edits doesn't sum every chat's diffs each time`() = runTest {
        repeat(50) { c ->
            chat("old$c")
            repeat(4) { t -> stored("old$c", "old$c-t$t", 1_000) }
        }
        chat("c")
        repeat(20) { i -> edit("f${i % 5}.txt", "v$i\n", "t${i / 7}") }
        // Once, to learn the total; after that each edit only adds its own diff.
        assertEquals(1, sums)
        assertEquals(200 + 5 + 5 + 5, db.fileChangeRows.size)
    }

    @Test
    fun `crossing the overall cap still drops the oldest turns, summing only then`() = runTest {
        repeat(8) { i ->
            chat("old$i")
            stored("old$i", "old-t$i", 990_000)
        }
        chat("c")
        edit("small.txt", "a\n", "t0")
        edit("small.txt", "b\n", "t0")
        assertEquals(1, sums)
        assertEquals(9, db.fileChangeRows.map { it.turnId }.distinct().size)
        // About 180k characters more passes 8M: the oldest turn goes, and only then is the table summed again.
        val big = (1..7_000).joinToString("\n", postfix = "\n") { "line $it with some text" }
        edit("big.txt", big, "t1")
        assertEquals(2, sums)
        val turns = db.fileChangeRows.map { it.turnId }.toSet()
        assertFalse("old-t0" in turns)
        assertTrue("old-t1" in turns && "t1" in turns)
        assertTrue(db.fileChangeRows.sumOf { it.diff?.length ?: 0 } <= ChangeRepository.MAX_DIFF_CHARS)
        // A deleted chat's rows leave the running total too high at worst, so nothing more is dropped.
        db.conversationDao.delete("old1")
        edit("small.txt", "c\n", "t1")
        assertTrue("old-t2" in db.fileChangeRows.map { it.turnId })
    }

    private suspend fun summed() = db.fileChangeDao.turnSizesOldestFirst().sumOf { it.chars }

    @Test
    fun `the running total counts characters as the database does, emoji included`() = runTest {
        chat("c")
        edit("a.txt", "plain\n", "t0")
        edit("e.txt", "\uD83D\uDE00".repeat(100) + "\n", "t1")
        edit("e.txt", "\uD83C\uDF89 party \uD83D\uDE80\n", "t1")
        edit("f.txt", "\uD83D\uDC4D".repeat(1_000) + "\n", "t2")
        assertEquals(summed(), repo.trackedDiffChars)
    }

    @Test
    fun `the running total stays right through undo then edit again, and a file created and removed`() = runTest {
        chat("c")
        ws.resolve("a.txt").writeText("v0\n")
        edit("a.txt", "v1\n", "t1")
        edit("a.txt", "v2 longer\n", "t1")
        repo.undo(listOf(changes().single().id))
        // Changed again after the undo: tracked afresh, the undone row's diff no longer counted.
        edit("a.txt", "v3 after the undo\n", "t1")
        assertEquals(summed(), repo.trackedDiffChars)
        edit("tmp.txt", "short-lived\n", "t1")
        val entry = ws.trash(ws.resolve("tmp.txt"), TrashEntry.Reason.DELETED)
        repo.record(FileChange(ChangeOwner("c", "t1"), "call", "delete_path", "tmp.txt", true, entry.id))
        assertEquals(summed(), repo.trackedDiffChars)
        assertEquals(1, sums)
    }
}
