package dev.locus.core.data.agent

import dev.locus.core.agent.tools.ShellSnapshots
import dev.locus.core.data.acp.WorkspaceMediaSink
import dev.locus.core.data.repository.ChangeHistory
import dev.locus.core.data.repository.ChangeRepository
import dev.locus.core.data.repository.ChatDeleteNote
import dev.locus.core.data.repository.ChatDeleteNotes
import dev.locus.core.data.repository.ChatDeleter
import dev.locus.core.data.repository.FileEdit
import dev.locus.core.data.repository.ShellNote
import dev.locus.core.data.repository.ShellNotes
import dev.locus.core.model.FileTrees
import dev.locus.core.testing.Steps
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Something kept beside a deleted chat that can't be deleted yet leaves the delete's note, and the next start takes both
 * ([ChatDeleter.finishCutShort]; docs/design/chat-selection.md, "A delete ends whole"). One test per kind of file.
 */
class DeleteKeepsItsNoteTest {
    @Test
    fun `a coding agent's queued messages`() = retried({ g -> File(g.root, "external-queue/$CHAT.json") }, ::asFolder)

    @Test
    fun `a coding agent's kept run`() = retried({ g -> File(g.root, "kept-agents/$CHAT.json") }, ::asFolder)

    @Test
    fun `a temporary file beside a coding agent's queue`() = retried({ g -> File(g.root, "external-queue/$CHAT.json.tmp") }, ::asFolder)

    @Test
    fun `a coding agent's full texts`() = retried({ g -> File(g.root, "agent-full-texts/$CHAT/a1.txt") }, ::inClosedFolder)

    @Test
    fun `copies of Linux files, with a link on the way to them`() = retried({ g -> File(g.workspace.base, "${WorkspaceMediaSink.linuxCopies(CHAT)}/p.jpg") }) { copy ->
        // Linux can put a link where the chat's folder was: nothing behind it is touched.
        val elsewhere = Files.createTempDirectory("elsewhere").toFile()
        File(elsewhere, "linux").mkdirs()
        val secret = File(elsewhere, "linux/p.jpg").apply { writeText("not the chat's") }
        val folder = checkNotNull(copy.parentFile?.parentFile)
        folder.parentFile?.mkdirs()
        Files.createSymbolicLink(folder.toPath(), elsewhere.toPath())
        return@retried {
            assertTrue(secret.isFile, "a file behind the link")
            Files.delete(folder.toPath())
            FileTrees.delete(elsewhere)
        }
    }

    @Test
    fun `a temporary chat's long output`() = retried({ g -> File(g.workspace.base, ".locus/out/$OUTPUT") }, ::inClosedFolder)

    @Test
    fun `an edit history`() = retried({ g -> historyDir(g).resolve("$TURN.json") }) { file ->
        ChangeHistory(file.parentFile).append(TURN, FileEdit("a.md", "c", "write_file", 1, diff = "+a"))
        closed(checkNotNull(file.parentFile))
    }

    @Test
    fun `a helper's report`() = retried({ g -> File(g.context.noBackupFilesDir, "helper-reports/helper.json") }) { file ->
        file.parentFile?.mkdirs()
        file.writeText(Json.encodeToString(SavedHelperReport.serializer(), SavedHelperReport("helper", CHAT, "done", "report", 1)))
        closed(checkNotNull(file.parentFile))
    }

    @Test
    fun `a command note that couldn't be taken out of its file`() {
        val dir = Files.createTempDirectory("shell-notes").toFile()
        try {
            val file = File(dir, "notes.json")
            val notes = ShellNotes(file)
            notes.add(ShellNote(CHAT, TURN, "call", ShellSnapshots.SkipReason.entries.first(), 1))
            assertTrue(notes.forget(listOf("another")), "nothing to write")
            file.delete()
            File(file, "in the way").mkdirs()
            assertFalse(notes.forget(listOf(CHAT)))
        } finally {
            FileTrees.delete(dir)
        }
    }

    /**
     * The chat's rows are gone and [hold] keeps the file [of] names from being deleted, until what it returns is run: the
     * note stays over one start, and the next takes the file and the note.
     */
    private fun retried(of: (TestGraph) -> File, hold: (File) -> () -> Unit) = runTest {
        val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler), steps = Steps())
        val file = of(g)
        notes(g).open(ChatDeleteNote(mapOf(CHAT to listOf(TURN)), external = true, outputs = setOf(OUTPUT)))
        val release = hold(file)
        try {
            assertEquals(1, start(g))
            assertTrue(FileTrees.exists(file), "it could be deleted after all")
            assertEquals(1, left(g).size, "the note stays")
        } finally {
            release()
        }
        assertEquals(1, start(g))
        assertFalse(FileTrees.exists(file), "still there")
        assertEquals(emptyList(), left(g))
    }

    /** What a new process does with the notes; how many there were. */
    private suspend fun TestScope.start(g: TestGraph): Int {
        val io = StandardTestDispatcher(testScheduler)
        val changes = ChangeRepository(g.database.fileChangeDao, g.workspace, g.fileReads, io, ChangeHistory(historyDir(g)))
        return ChatDeleter(
            g.conversations, g.runner, browser = null, drafts = null, external = g.externalAgents, appLock = null,
            notes = notes(g), changes = changes, workspace = g.workspace, io = io,
        ).finishCutShort()
    }

    private fun TestScope.notes(g: TestGraph) = ChatDeleteNotes(File(g.root, "notes"), StandardTestDispatcher(testScheduler))

    private fun left(g: TestGraph) = File(g.root, "notes").list().orEmpty().toList()

    private fun historyDir(g: TestGraph) = File(g.root, "change-history")

    /** A folder with something in it where the file would be: a plain delete refuses it. */
    private fun asFolder(file: File): () -> Unit {
        val inside = File(file, "inside")
        inside.mkdirs()
        return { inside.delete() }
    }

    private fun inClosedFolder(file: File): () -> Unit {
        file.parentFile?.mkdirs()
        file.writeText("long")
        return closed(checkNotNull(file.parentFile))
    }

    /** [folder] can't be changed. Root can change any, so there is nothing to test there. */
    private fun closed(folder: File): () -> Unit {
        folder.setWritable(false)
        assumeTrue("this user can write anywhere", !Files.isWritable(folder.toPath()))
        return { folder.setWritable(true) }
    }

    private companion object {
        const val CHAT = "0b6a4f1e-2c3d-4e5f-8a9b-0c1d2e3f4a5b"
        const val TURN = "turn-1"
        const val OUTPUT = "20261101-142233-3fa-web_read.log"
    }
}
