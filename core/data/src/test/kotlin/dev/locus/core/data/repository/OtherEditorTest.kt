package dev.locus.core.data.repository

import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.tools.ChangeOwner
import dev.locus.core.agent.tools.ChangeRecorder
import dev.locus.core.agent.tools.ConnectedFolderSource
import dev.locus.core.agent.tools.FileChange
import dev.locus.core.agent.tools.FileReads
import dev.locus.core.agent.tools.LeftState
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.agent.tools.workspaceTools
import dev.locus.core.data.acp.ProjectFiles
import dev.locus.core.database.ConversationEntity
import dev.locus.core.model.ConnectedFolder
import dev.locus.core.testing.DirectoryTree
import dev.locus.core.testing.FakeDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The real file tools and the real change records, with another app saving the file after the tool wrote it and
 * before the change is recorded (#857): rewind must see that version as changed since and leave it alone.
 */
class OtherEditorTest {
    private val base: File = Files.createTempDirectory("locus").toFile()
    private val vault = File(base, "Vault").apply { mkdirs() }
    private val source = object : ConnectedFolderSource {
        override fun folders() = listOf(ConnectedFolder("v1", "vault", "file://$vault"))
        override fun tree(folder: ConnectedFolder) = DirectoryTree(vault)
    }
    private val ws = Workspace(File(base, "workspace"), File(base, "trash"), connectedFolders = source)
    private val db = FakeDatabase()
    private val reads = FileReads()
    private val repo = ChangeRepository(db.fileChangeDao, ws, reads, kotlinx.coroutines.Dispatchers.IO)

    /** Runs just before each change reaches the repository: another app's save. */
    private var otherApp: (FileChange) -> Unit = {}
    private val tools = workspaceTools(ws, reads = reads, changes = ChangeRecorder { otherApp(it); repo.record(it) }).associateBy { it.spec.name }

    @After
    fun cleanup() {
        base.deleteRecursively()
    }

    private fun json(v: Any): JsonElement = when (v) {
        is JsonElement -> v
        is Boolean -> JsonPrimitive(v)
        else -> JsonPrimitive(v.toString())
    }

    private suspend fun run(name: String, vararg args: Pair<String, Any>): ToolResult {
        val tool: Tool = tools.getValue(name)
        val ctx = ToolCallContext("c", "call-$name", depth = 0, reviewer = null, changeOwner = ChangeOwner("c", "t2"))
        return withContext(ctx) { tool.execute(JsonObject(args.associate { (k, v) -> k to json(v) })) }.also { assertFalse(it.isError, it.content) }
    }

    /** Where another app saves [path] (a workspace path or `folders/vault/…`). */
    private fun onDisk(path: String) = if (path.startsWith("folders/vault/")) File(vault, path.removePrefix("folders/vault/")) else ws.resolve(path)

    /** Another app saves "theirs <path>" at each of [paths] as their change is recorded. */
    private fun othersSave(vararg paths: String) {
        otherApp = { c -> if (c.path in paths) onDisk(c.path).apply { parentFile?.mkdirs() }.writeText("theirs ${c.path}\n") }
    }

    /** Rewinding the turn leaves every one of [paths] as the other app saved it, reported, and puts nothing new in the trash. */
    private suspend fun assertLeftAlone(vararg paths: String) {
        val plan = repo.rewindPlan("c", listOf("t2"))
        assertEquals(paths.toSet(), plan.map { it.path }.toSet())
        assertTrue(plan.all { it.state == RewindFile.State.CHANGED_SINCE }, plan.toString())
        assertTrue(repo.observe("c").first().all { repo.check(it.id).changedSince })
        val trashed = ws.trashEntries().size
        val outcome = repo.rewind("c", listOf("t2"))
        assertTrue(outcome.restored.isEmpty(), outcome.toString())
        paths.forEach { assertEquals("theirs $it\n", onDisk(it).readText()) }
        assertEquals(trashed, ws.trashEntries().size)
    }

    private suspend fun chat() = db.conversationDao.upsert(ConversationEntity("c", "Chat", null, "", 0, 0))

    @Test
    fun `write_file, new and replaced`() = runTest {
        chat()
        ws.resolve("old.txt").writeText("old\n")
        run("read_file", "path" to "old.txt")
        othersSave("new.txt", "old.txt")
        run("write_file", "path" to "new.txt", "content" to "mine\n")
        run("write_file", "path" to "old.txt", "content" to "mine\n")
        assertLeftAlone("new.txt", "old.txt")
    }

    @Test
    fun `edit_file and multi_edit`() = runTest {
        chat()
        ws.resolve("a.txt").writeText("one\ntwo\n")
        ws.resolve("b.txt").writeText("one\ntwo\n")
        run("read_file", "path" to "a.txt")
        run("read_file", "path" to "b.txt")
        othersSave("a.txt", "b.txt")
        run("edit_file", "path" to "a.txt", "old_text" to "two", "new_text" to "three")
        val edit = JsonObject(mapOf("old_text" to JsonPrimitive("one"), "new_text" to JsonPrimitive("1")))
        run("multi_edit", "path" to "b.txt", "edits" to JsonArray(listOf(edit)))
        assertLeftAlone("a.txt", "b.txt")
        // The diff is the agent's edit, never the other app's version.
        val diff = repo.observe("c").first().single { it.path == "a.txt" }.diff.orEmpty()
        assertTrue("+three" in diff && "theirs" !in diff, diff)
    }

    @Test
    fun `move_path, both ends`() = runTest {
        chat()
        ws.resolve("a.txt").writeText("moved\n")
        othersSave("a.txt", "b.txt")
        run("move_path", "from" to "a.txt", "to" to "b.txt")
        assertLeftAlone("a.txt", "b.txt")
    }

    @Test
    fun `copy_path and delete_path`() = runTest {
        chat()
        ws.resolve("a.txt").writeText("copied\n")
        ws.resolve("gone.txt").writeText("deleted\n")
        othersSave("c.txt", "gone.txt")
        run("copy_path", "from" to "a.txt", "to" to "c.txt")
        run("delete_path", "path" to "gone.txt")
        assertLeftAlone("c.txt", "gone.txt")
        assertEquals("copied\n", ws.resolve("a.txt").readText())
    }

    @Test
    fun `a connected folder's file`() = runTest {
        chat()
        File(vault, "note.md").writeText("old\n")
        run("read_file", "path" to "folders/vault/note.md")
        othersSave("folders/vault/note.md", "folders/vault/new.md")
        run("write_file", "path" to "folders/vault/note.md", "content" to "mine\n")
        run("write_file", "path" to "folders/vault/new.md", "content" to "mine\n")
        assertLeftAlone("folders/vault/note.md", "folders/vault/new.md")
    }

    @Test
    fun `an edit nobody else touched is still put back`() = runTest {
        chat()
        ws.resolve("a.txt").writeText("one\ntwo\n")
        run("read_file", "path" to "a.txt")
        run("edit_file", "path" to "a.txt", "old_text" to "two", "new_text" to "three")
        run("write_file", "path" to "new.txt", "content" to "mine\n")
        ws.resolve("b.txt").writeText("b\n")
        run("move_path", "from" to "b.txt", "to" to "c.txt")
        val plan = repo.rewindPlan("c", listOf("t2"))
        assertTrue(plan.all { it.state == RewindFile.State.RESTORE }, plan.toString())
        assertEquals(setOf("a.txt", "new.txt", "b.txt", "c.txt"), repo.rewind("c", listOf("t2")).restored.toSet())
        assertEquals("one\ntwo\n", ws.resolve("a.txt").readText())
        assertEquals("b\n", ws.resolve("b.txt").readText())
        assertFalse(ws.resolve("new.txt").exists())
        assertFalse(ws.resolve("c.txt").exists())
    }

    @Test
    fun `an external agent's write through ProjectFiles`() = runTest {
        chat()
        ws.resolve("projects/app/old.txt").apply { parentFile.mkdirs() }.writeText("old\n")
        val recorded = mutableListOf<FileChange>()
        val files = ProjectFiles(ws) { recorded += it; otherApp(it); repo.record(it) }
        othersSave("projects/app/old.txt", "projects/app/new.txt")
        files.write("c", "/workspace/projects/app", "/workspace/projects/app/old.txt", "mine\n", "t2", "w1")
        files.write("c", "/workspace/projects/app", "/workspace/projects/app/new.txt", "mine\n", "t2", "w2")
        recorded.forEach { assertEquals("mine\n", assertIs<LeftState.Present>(it.left).text) }
        assertLeftAlone("projects/app/old.txt", "projects/app/new.txt")
    }
}
