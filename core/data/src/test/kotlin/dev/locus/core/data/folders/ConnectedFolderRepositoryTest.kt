package dev.locus.core.data.folders

import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolRegistry
import dev.locus.core.agent.tools.ChangeOwner
import dev.locus.core.agent.tools.FileReads
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.agent.tools.workspaceTools
import dev.locus.core.data.repository.ChangeRepository
import dev.locus.core.data.repository.RewindFile
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.data.repository.UndoBlock
import dev.locus.core.data.repository.UndoCheck
import dev.locus.core.data.repository.UndoOutcome
import dev.locus.core.database.ConversationEntity
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.RememberedApproval
import dev.locus.core.testing.FakeDatabase
import dev.locus.core.testing.FakeFolderGrants
import dev.locus.core.testing.InMemoryDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Connected folders end to end: connecting, the changes card's undo, permission loss and disconnecting (docs/design/connected-folders.md). */
class ConnectedFolderRepositoryTest {
    private val base: File = Files.createTempDirectory("locus-folders").toFile()
    private val vault = File(base, "phone/Documents/Obsidian/Vault").apply { mkdirs() }
    private val store = InMemoryDataStore(AppSettings())
    private val grants = FakeFolderGrants()
    private val folders = ConnectedFolderRepository(store, grants, scope = null)
    private val ws = Workspace(File(base, "workspace"), File(base, "trash"), connectedFolders = folders)
    private val db = FakeDatabase()
    private val reads = FileReads()
    private val changes = ChangeRepository(db.fileChangeDao, ws, reads, kotlinx.coroutines.Dispatchers.IO)
    private val tools = ToolRegistry(workspaceTools(ws, reads = reads, changes = changes))

    @After
    fun cleanup() {
        base.deleteRecursively()
    }

    private suspend fun call(tool: String, vararg args: Pair<String, String>) =
        withContext(ToolCallContext("c", "call-$tool", 0, null, changeOwner = ChangeOwner("c", "t1"))) {
            tools[tool]!!.execute(buildJsonObject { args.forEach { (k, v) -> put(k, JsonPrimitive(v)) } })
        }

    private suspend fun connect(name: String = "vault"): String {
        val uri = grants.uriOf(vault)
        val picked = folders.describe(uri)
        assertEquals("Vault", picked.displayName)
        return folders.connect(uri, name, readOnly = false, source = picked.source).id
    }

    /** daily.md as the user had it ("one"), then as the agent left it ("two"). */
    private suspend fun editedDaily() {
        db.conversationDao.upsert(ConversationEntity("c", "Chat", null, "", 0, 0))
        connect()
        File(vault, "daily.md").writeText("one\n")
        call("read_file", "path" to "folders/vault/daily.md")
        call("edit_file", "path" to "folders/vault/daily.md", "old_text" to "one", "new_text" to "two")
    }

    @Test
    fun `an undo whose write fails puts the file back as it was, and it can be undone later`() = runTest {
        editedDaily()
        val trashed = ws.trashEntries().size
        grants.failingWrites = 1
        assertEquals(UndoOutcome(failed = listOf("folders/vault/daily.md")), changes.undoTurn("c", "t1"))
        assertEquals("two\n", File(vault, "daily.md").readText())
        assertEquals(trashed, ws.trashEntries().size)

        assertEquals(listOf("folders/vault/daily.md"), changes.undoTurn("c", "t1").restored)
        assertEquals("one\n", File(vault, "daily.md").readText())
    }

    @Test
    fun `an undo that can't put anything back says the file isn't whole, and both versions are kept`() = runTest {
        editedDaily()
        grants.failingWrites = 2
        assertEquals(UndoOutcome(incomplete = listOf("folders/vault/daily.md")), changes.undoTurn("c", "t1"))
        val kept = ws.trashEntries().filter { it.originalPath == "folders/vault/daily.md" }.map { ws.trashPayload(it.id)!!.readText() }
        assertEquals(setOf("one\n", "two\n"), kept.toSet())
        // No half-written file is left in its place, and the change can still be undone.
        assertFalse(File(vault, "daily.md").exists())
        assertFalse(changes.observe("c").first().single().undone)
        assertEquals(listOf("folders/vault/daily.md"), changes.undoTurn("c", "t1").restored)
        assertEquals("one\n", File(vault, "daily.md").readText())
    }

    /** Undo and a rewind of new.md, made by the agent, both leave it and say so. */
    private suspend fun assertNewStays(why: UndoCheck = UndoCheck(false, UndoBlock.UNREADABLE), state: RewindFile.State = RewindFile.State.BLOCKED) {
        val path = "folders/vault/new.md"
        val row = changes.observe("c").first().single()
        assertEquals(why, changes.check(row.id))
        assertEquals(why, changes.checkTurn("c", "t1"))
        assertEquals(state, changes.rewindPlan("c", listOf("t1")).single().state)
        assertEquals(UndoOutcome(failed = listOf(path)), changes.undoTurn("c", "t1"))
        val rewound = changes.rewind("c", listOf("t1"))
        assertEquals(listOf(path to state), rewound.skipped.map { it.path to it.state })
        assertTrue(rewound.restored.isEmpty())
        assertFalse(changes.observe("c").first().single().undone)
    }

    @Test
    fun `a file the agent made isn't undone while its folder can't be reached`() = runTest {
        db.conversationDao.upsert(ConversationEntity("c", "Chat", null, "", 0, 0))
        val id = connect()
        call("write_file", "path" to "folders/vault/new.md", "content" to "fresh\n")
        val uri = grants.uriOf(vault)

        grants.revoke(uri)
        assertNewStays()
        grants.take(uri)

        val away = File(base, "card-out")
        assertTrue(vault.renameTo(away))
        assertNewStays()
        assertTrue(away.renameTo(vault))

        folders.remove(id)
        assertNewStays(UndoCheck(false, UndoBlock.FOLDER_GONE, "vault"), RewindFile.State.FOLDER_GONE)
        assertEquals("fresh\n", File(vault, "new.md").readText())

        connect()
        assertEquals(listOf("folders/vault/new.md"), changes.undoTurn("c", "t1").restored)
        assertFalse(File(vault, "new.md").exists())
    }

    @Test
    fun `an edit isn't undone while its folder is connected under another name`() = runTest {
        editedDaily()
        folders.remove(folders.folders().single().id)
        connect("other")
        assertEquals(UndoCheck(false, UndoBlock.FOLDER_GONE, "vault"), changes.check(changes.observe("c").first().single().id))
        assertEquals(UndoOutcome(failed = listOf("folders/vault/daily.md")), changes.undoTurn("c", "t1"))
    }

    @Test
    fun `an edit can be undone again once its folder is connected again under its name`() = runTest {
        editedDaily()
        folders.remove(folders.folders().single().id)
        val gone = UndoCheck(false, UndoBlock.FOLDER_GONE, "vault")
        assertEquals(gone, changes.checkTurn("c", "t1"))
        assertEquals(RewindFile.State.FOLDER_GONE, changes.rewindPlan("c", listOf("t1")).single().state)

        connect()
        assertEquals(UndoCheck(false), changes.checkTurn("c", "t1"))
        assertEquals(listOf("folders/vault/daily.md"), changes.undoTurn("c", "t1").restored)
        assertEquals("one\n", File(vault, "daily.md").readText())
    }

    @Test
    fun `an edit isn't undone in another folder that has its folder's name now`() = runTest {
        editedDaily()
        folders.remove(folders.folders().single().id)
        val other = File(base, "phone/Documents/Other").apply { mkdirs() }
        File(other, "daily.md").writeText("two\n")
        folders.connect(grants.uriOf(other), "vault", readOnly = false, source = "Other")
        assertEquals(UndoCheck(false, UndoBlock.FOLDER_TAKEN, "vault"), changes.checkTurn("c", "t1"))
        assertEquals(RewindFile.State.FOLDER_GONE, changes.rewindPlan("c", listOf("t1")).single().state)
        assertEquals(UndoOutcome(failed = listOf("folders/vault/daily.md")), changes.undoTurn("c", "t1"))
        assertEquals("two\n", File(other, "daily.md").readText())
    }

    @Test
    fun `a turn that can't be undone names the folder to connect again before a version that's gone`() = runTest {
        ws.resolve("a.txt").writeText("a\n")
        editedDaily()
        call("read_file", "path" to "a.txt")
        call("edit_file", "path" to "a.txt", "old_text" to "a", "new_text" to "b")
        ws.trashEntries().filter { it.originalPath == "a.txt" }.forEach { ws.purgeTrash(it.id) }
        folders.remove(folders.folders().single().id)
        assertEquals(UndoCheck(false, UndoBlock.FOLDER_GONE, "vault"), changes.checkTurn("c", "t1"))
        assertEquals(
            mapOf("a.txt" to RewindFile.State.GONE, "folders/vault/daily.md" to RewindFile.State.FOLDER_GONE),
            changes.rewindPlan("c", listOf("t1")).associate { it.path to it.state },
        )
    }

    @Test
    fun `a file the agent made that is really gone counts as undone`() = runTest {
        db.conversationDao.upsert(ConversationEntity("c", "Chat", null, "", 0, 0))
        connect()
        call("write_file", "path" to "folders/vault/new.md", "content" to "fresh\n")
        File(vault, "new.md").delete()
        assertEquals(listOf("folders/vault/new.md"), changes.undoTurn("c", "t1").restored)
    }

    @Test
    fun `a rewind names a file that didn't go back whole apart from the ones left`() = runTest {
        editedDaily()
        grants.failingWrites = 2
        val outcome = changes.rewind("c", listOf("t1"))
        assertEquals(listOf("folders/vault/daily.md"), outcome.incomplete)
        assertTrue(outcome.restored.isEmpty() && outcome.skipped.isEmpty())
    }

    @Test
    fun `undo puts a connected folder's file back from Locus's trash`() = runTest {
        db.conversationDao.upsert(ConversationEntity("c", "Chat", null, "", 0, 0))
        connect()
        File(vault, "daily.md").writeText("one\n")
        call("read_file", "path" to "folders/vault/daily.md")
        call("edit_file", "path" to "folders/vault/daily.md", "old_text" to "one", "new_text" to "two")
        call("write_file", "path" to "folders/vault/new.md", "content" to "fresh\n")
        val rows = changes.observe("c").first()
        val edited = rows.single { it.path == "folders/vault/daily.md" }
        assertEquals(TrackedChange.Kind.MODIFIED, edited.kind)
        assertEquals("--- a/folders/vault/daily.md\n+++ b/folders/vault/daily.md\n@@ -1 +1 @@\n-one\n+two\n", edited.diff)
        assertEquals(TrackedChange.Kind.CREATED, rows.single { it.path == "folders/vault/new.md" }.kind)

        assertEquals(setOf("folders/vault/daily.md", "folders/vault/new.md"), changes.undoTurn("c", "t1").restored.toSet())
        assertEquals("one\n", File(vault, "daily.md").readText())
        assertFalse(File(vault, "new.md").exists())
        // The chat read the file before the undo, so it must read it again.
        val again = runCatching { call("edit_file", "path" to "folders/vault/daily.md", "old_text" to "one", "new_text" to "x") }
        assertTrue(again.getOrNull()?.isError == true || again.isFailure)
        assertEquals("one\n", File(vault, "daily.md").readText())
    }

    @Test
    fun `status follows the grant and the folder, and connecting checks the name`() = runTest {
        val id = connect()
        val folder = folders.folders().single { it.id == id }
        assertEquals(FolderStatus.OK, folders.status(folder))
        assertFailsWith<IllegalArgumentException> { folders.connect(grants.uriOf(File(base, "other").apply { mkdirs() }), "vault", false, "") }
        grants.revoke(folder.treeUri)
        assertEquals(FolderStatus.PERMISSION_LOST, folders.status(folder))
        val lost = runCatching { call("read_file", "path" to "folders/vault/x.md") }.exceptionOrNull()
        assertTrue("no longer has access" in lost?.message.orEmpty(), lost?.message)
        // Picking it again restores access under the same name.
        folders.reconnect(id, folder.treeUri)
        assertEquals(FolderStatus.OK, folders.status(folders.folders().single()))
        vault.deleteRecursively()
        assertEquals(FolderStatus.GONE, folders.status(folders.folders().single()))
    }

    @Test
    fun `a provider that only grants reading connects read-only`() = runTest {
        grants.readOnlyProvider += grants.uriOf(vault)
        val id = connect()
        val folder = folders.folders().single { it.id == id }
        assertTrue(folder.readOnly)
        assertEquals(FolderStatus.PROVIDER_READ_ONLY, folders.status(folder))
    }

    @Test
    fun `disconnecting releases the grant and forgets its folder rules`() = runTest {
        val id = connect()
        store.updateData {
            it.copy(
                rememberedApprovals = listOf(
                    RememberedApproval("a", "write_file", ApprovalScopeKind.FOLDER, "folders/vault/daily"),
                    RememberedApproval("b", "write_file", ApprovalScopeKind.FOLDER, "folders/vaults"),
                    RememberedApproval("c", "write_file", ApprovalScopeKind.FOLDER, "src"),
                ),
            )
        }
        folders.remove(id)
        assertTrue(folders.folders().isEmpty())
        assertTrue(grants.held.isEmpty())
        assertEquals(listOf("b", "c"), store.data.first().rememberedApprovals.map { it.id })
        // The files themselves are untouched.
        assertTrue(vault.isDirectory)
    }
}
