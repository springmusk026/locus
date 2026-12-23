package dev.locus.core.data.repository

import dev.locus.core.agent.ChatScope
import dev.locus.core.agent.StaleChecks
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.tools.ChangeOwner
import dev.locus.core.agent.tools.FileChange
import dev.locus.core.agent.tools.FileReads
import dev.locus.core.agent.tools.ShellSnapshots
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.database.ConversationEntity
import dev.locus.core.model.ChatScopeSpec
import dev.locus.core.model.MemoryScope
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskRecord
import dev.locus.core.model.Verification
import dev.locus.core.testing.FakeDatabase
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A receipt's out-of-date tests from what [ChangeRepository] really keeps (docs/design/task-receipt.md, "When a result
 * is out of date"): a file tool's edit and a snapshotted command's changes after the tests, through [ReceiptInputs],
 * an undo, and the rows alone when no edit history was kept.
 */
class StaleReceiptsTest {
    private val base: File = Files.createTempDirectory("locus").toFile()
    private val ws = Workspace(File(base, "workspace"), File(base, "trash"))
    private val db = FakeDatabase()
    private val reads = FileReads()
    private val snapshots = ShellSnapshots(File(base, "snapshots"))
    private val notes = ShellNotes(File(base, "notes.json"))
    private val repo = ChangeRepository(db.fileChangeDao, ws, reads, Dispatchers.IO, ChangeHistory(File(base, "history")), snapshots, notes)
    private val tracker = ShellChangeTracker(ws, snapshots, repo, notes, Dispatchers.IO, { it == "p" })
    private val scope = ChatScopeSpec("p", "projects/app", MemoryScope.PROJECT_AND_GLOBAL)
    private val folder = File(base, "workspace/projects/app").apply { mkdirs() }
    private val t0 = 1_000_000L

    @After
    fun cleanup() {
        base.deleteRecursively()
    }

    private fun write(path: String, text: String) = File(folder, path).apply { parentFile.mkdirs(); writeText(text) }

    private fun msg(id: String, role: Role, at: Long, vararg parts: Part) = Message(id, "c", role, parts.toList(), t0 + at)

    /** Tests pass, the agent edits src/cart.ts, then runs the formatter, which rewrites src/checkout.ts and README.md. */
    private val path = listOf(
        msg("u", Role.USER, 0, Part.Text("Fix the cart total")),
        msg("a1", Role.ASSISTANT, 1_000, Part.ToolCall("c-test", "run_command", """{"command":"npm test"}""")),
        msg("r1", Role.TOOL, 6_000, Part.ToolResult("c-test", "run_command", "Exit code 0 (5.0 s).\nTests: 12 passed")),
        msg("a2", Role.ASSISTANT, 7_000, Part.ToolCall("c-edit", "edit_file", """{"path":"src/cart.ts"}""")),
        msg("r2", Role.TOOL, 7_500, Part.ToolResult("c-edit", "edit_file", "Edited src/cart.ts.")),
        msg("a3", Role.ASSISTANT, 8_000, Part.ToolCall("c-fmt", "run_command", """{"command":"npm run format"}""")),
        msg("r3", Role.TOOL, 9_000, Part.ToolResult("c-fmt", "run_command", "Exit code 0 (1.0 s).\nok")),
        msg("a4", Role.ASSISTANT, 10_000, Part.Text("Fixed the total.")),
    )

    private val inputs = ReceiptInputs(
        records = listOf(TaskRecord("t", "c", t0, t0 + 20_000, TaskOutcome.DONE)),
        stale = StaleChecks.Scope(projectFolder = "projects/app", commandsTracked = true),
    )

    private fun testsIn(changes: List<TrackedChange>) = inputs.receipts(path, changes).single().checks.single { it.kind == Verification.Kind.TEST }

    @Test
    fun `tracked edits and a command's changes after the tests make them out of date`() = runTest {
        db.conversationDao.upsert(ConversationEntity("c", "Chat", null, "", 0, 0))
        write("src/checkout.ts", "export const total = 1\n")
        write("README.md", "# Shop\n")
        val owner = ChangeOwner("c", "a1")
        repo.clock = { t0 + 7_100 }
        write("src/cart.ts", "export const cart = []\n")
        repo.record(FileChange(owner, "c-edit", "edit_file", "projects/app/src/cart.ts", existedBefore = false, beforeTrashId = null))
        repo.clock = { t0 + 8_500 }
        val ctx = ToolCallContext("c", "c-fmt", 0, null, changeOwner = owner)
        withContext(ctx + ChatScope.element(scope)) {
            tracker.track {
                write("src/checkout.ts", "export const total = 2\n")
                write("README.md", "# Shop, formatted\n")
                ToolResult("Exit code 0 (1.0 s).\nok")
            }
        }

        val tracked = repo.observe("c").first()
        val tests = testsIn(tracked)
        assertEquals(listOf("src/cart.ts", "src/checkout.ts"), tests.outdatedBy)
        assertTrue(!tests.confirmed && !tests.mayBeOutdated)

        // The user undoes the new src/cart.ts (made only after the tests) while the task runs: the formatter's change still counts.
        repo.clock = { t0 + 15_000 }
        repo.undo(listOf(tracked.single { it.path.endsWith("cart.ts") }.id))
        val undone = repo.observe("c").first()
        assertEquals(t0 + 15_000, undone.single { it.path.endsWith("cart.ts") }.undoneAt)
        assertEquals(listOf("src/checkout.ts"), testsIn(undone).outdatedBy)

        // After a restored backup there's no edit history: each row's own call and time decide.
        val restored = ChangeRepository(db.fileChangeDao, ws, reads, Dispatchers.IO).observe("c").first()
        assertTrue(restored.all { it.edits.isEmpty() })
        assertEquals(listOf("src/checkout.ts"), testsIn(restored).outdatedBy)

        // Undoing the formatter's change after the task ended (at 20 s) doesn't change the task's receipt.
        repo.clock = { t0 + 40_000 }
        repo.undo(listOf(undone.single { it.path.endsWith("checkout.ts") }.id))
        val later = repo.observe("c").first()
        assertEquals(t0 + 40_000, later.single { it.path.endsWith("checkout.ts") }.undoneAt)
        assertEquals(listOf("src/checkout.ts"), testsIn(later).outdatedBy)
    }

    @Test
    fun `the scope follows the chat's project and its own settings, and claims nothing when the project can't be read`() = runTest {
        val g = TestGraph(backgroundScope)
        g.database.conversationDao.upsert(ConversationEntity("gone", "Chat", null, "", 0, 0, projectId = "deleted-project"))
        val gone = g.receipts.inputs("gone").first().stale
        assertFalse(gone.known, gone.toString())

        val project = assertNotNull(g.projects.create("Shop"))
        g.database.conversationDao.upsert(ConversationEntity("shop", "Chat", null, "", 0, 0, projectId = project.id))
        assertEquals(StaleChecks.Scope(projectFolder = project.folder), g.receipts.inputs("shop").first().stale)
        g.settingsRepository.setShellSnapshots(project.id, true)
        assertTrue(g.receipts.inputs("shop").first().stale.commandsTracked)
        // A chat outside projects covers the workspace, as before.
        g.database.conversationDao.upsert(ConversationEntity("plain", "Chat", null, "", 0, 0))
        assertEquals(StaleChecks.Scope(), g.receipts.inputs("plain").first().stale)
    }
}
