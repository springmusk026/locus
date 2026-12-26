package dev.locus.core.agent

import dev.locus.core.agent.tools.ChangeOwner
import dev.locus.core.agent.tools.ChangeRecorder
import dev.locus.core.agent.tools.ConnectedFiles
import dev.locus.core.agent.tools.ConnectedFolderSource
import dev.locus.core.agent.tools.DocEntry
import dev.locus.core.agent.tools.DocTree
import dev.locus.core.agent.tools.DocTreeException
import dev.locus.core.agent.tools.DocTreeException.Problem
import dev.locus.core.agent.tools.FileChange
import dev.locus.core.agent.tools.TrashEntry
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.agent.tools.workspaceTools
import dev.locus.core.model.ConnectedFolder
import dev.locus.core.model.FileTrees
import dev.locus.core.model.JvmNoFollowOpener
import dev.locus.core.model.NoFollowFiles
import dev.locus.core.model.NoFollowOpener
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The file tools never lose or damage a file when a write, a delete or a storage app goes wrong, nor when its text isn't UTF-8. */
class KeepsFilesTest {
    private val tmp: File = Files.createTempDirectory("locus-keeps").toFile().canonicalFile
    private val vaultDir = File(tmp, "phone/Vault").apply { mkdirs() }

    /** A storage app over a directory; each hook stands in for one of its calls. */
    private inner class Storage : DocTree {
        var onDelete: ((File) -> Unit)? = null
        var onCreate: ((File, String) -> String)? = null
        var onRename: ((File, String) -> String)? = null
        var onWrite: ((File, ByteArray) -> Unit)? = null
        var sizes = true

        /** Changes what a folder lists. */
        var onList: ((File, List<DocEntry>) -> List<DocEntry>)? = null

        /** Whether the last write was given as a stream from a file, not as bytes held in memory. */
        var streamed = false

        private fun at(path: List<String>): File =
            path.fold(vaultDir) { d, p -> File(d, p) }.also { if (!it.exists()) throw DocTreeException(Problem.NOT_FOUND, "missing") }

        private fun entry(f: File) = DocEntry(f.name, f.isDirectory, if (f.isFile && sizes) f.length() else 0, f.lastModified())
        override fun root() = entry(vaultDir)
        override fun list(path: List<String>) = at(path).let { d -> d.listFiles().orEmpty().map(::entry).let { onList?.invoke(d, it) ?: it } }
        override fun open(path: List<String>): InputStream = at(path).inputStream()
        override fun write(path: List<String>, content: InputStream) {
            streamed = content !is java.io.ByteArrayInputStream
            at(path).let { f -> onWrite?.invoke(f, content.readBytes()) ?: f.outputStream().use { content.copyTo(it) } }
        }
        override fun createFile(parent: List<String>, name: String) =
            onCreate?.invoke(at(parent), name) ?: name.also { File(at(parent), it).createNewFile() }
        override fun createDirectory(parent: List<String>, name: String) =
            onCreate?.invoke(at(parent), name) ?: name.also { File(at(parent), it).mkdir() }
        override fun delete(path: List<String>) { at(path).let { f -> onDelete?.invoke(f) ?: f.deleteRecursively() } }
        override fun rename(path: List<String>, newName: String): String =
            at(path).let { f -> onRename?.invoke(f, newName) ?: newName.also { f.renameTo(File(f.parentFile, it)) } }
    }

    private val storage = Storage()
    private val folder = ConnectedFolder("v1", "vault", "content://tree/vault")
    private val source = object : ConnectedFolderSource {
        override fun folders() = listOf(folder)
        override fun tree(folder: ConnectedFolder) = storage
    }
    private var now = 1_000_000L
    private val ws = Workspace(File(tmp, "files/workspace"), File(tmp, "trash"), clock = { now }, connectedFolders = source)
    private val recorded = mutableListOf<FileChange>()
    private val tools = ToolRegistry(workspaceTools(ws, changes = ChangeRecorder { recorded += it }))
    private val opener = NoFollowFiles.opener

    @AfterTest
    fun cleanUp() {
        NoFollowFiles.opener = opener
        FileTrees.delete(tmp)
    }

    private suspend fun run(name: String, vararg args: Pair<String, String>): ToolResult = try {
        withContext(ToolCallContext("chat", "call", 0, null, changeOwner = ChangeOwner("chat", "turn"))) {
            tools[name]!!.execute(JsonObject(args.associate { (k, v) -> k to JsonPrimitive(v) }))
        }
    } catch (e: ToolException) {
        ToolResult.error(e.message.orEmpty())
    } catch (e: IOException) {
        ToolResult.error(e.message.orEmpty())
    }

    private fun vault(path: String) = File(vaultDir, path)
    private fun file(path: String) = File(ws.base, path)

    // ---- Deletes in a connected folder

    private fun box() {
        vault("box/in").mkdirs()
        vault("box/a.md").writeText("a")
        vault("box/in/b.md").writeText("b")
    }

    @Test
    fun `a folder delete that fails half-way keeps the copy, and Restore brings all of it back`() = runTest {
        box()
        storage.onDelete = { f ->
            File(f, "in").deleteRecursively()
            throw DocTreeException(Problem.REJECTED, "it didn't delete it")
        }
        val result = run("delete_path", "path" to "folders/vault/box")
        assertTrue(result.isError && "may be gone already" in result.content && "trash" in result.content, result.content)
        val kept = ws.trashEntries().single()
        storage.onDelete = null
        ws.restore(kept.id)
        assertEquals("a" to "b", vault("box/a.md").readText() to vault("box/in/b.md").readText())
    }

    @Test
    fun `a delete that fails with everything still there leaves no copy behind`() = runTest {
        box()
        storage.onDelete = { throw DocTreeException(Problem.REJECTED, "it didn't delete it") }
        val result = run("delete_path", "path" to "folders/vault/box")
        assertTrue(result.isError && "may be gone" !in result.content, result.content)
        assertTrue(ws.trashEntries().isEmpty())
        // The same from a storage app that reports no sizes.
        storage.sizes = false
        assertFalse("may be gone" in run("delete_path", "path" to "folders/vault/box").content)
        assertTrue(ws.trashEntries().isEmpty())
    }

    @Test
    fun `the copy kept before a delete has files another app just added`() = runTest {
        box()
        run("list_files", "path" to "folders/vault/box")
        vault("box/synced.md").writeText("new")
        assertFalse(run("delete_path", "path" to "folders/vault/box").isError)
        assertEquals("new", File(ws.trashPayload(ws.trashEntries().single().id)!!, "synced.md").readText())
    }

    // ---- Names the storage app gives

    @Test
    fun `an item that was there is never deleted when the storage app answers a create with it`() = runTest {
        vault("Notes").mkdirs()
        vault("Notes/keep.md").writeText("keep")
        vault("Todo.md").writeText("keep too")
        storage.onCreate = { dir, name -> dir.list().orEmpty().first { it.equals(name, ignoreCase = true) } }
        val made = run("make_directory", "path" to "folders/vault/notes")
        val written = run("write_file", "path" to "folders/vault/todo.md", "content" to "x")
        assertTrue(made.isError && "'Notes'" in made.content, made.content)
        assertTrue(written.isError && "'Todo.md'" in written.content, written.content)
        assertEquals("keep" to "keep too", vault("Notes/keep.md").readText() to vault("Todo.md").readText())
    }

    @Test
    fun `an item made under another name is removed again`() = runTest {
        storage.onCreate = { dir, name -> "$name (1)".also { File(dir, it).createNewFile() } }
        assertTrue(run("write_file", "path" to "folders/vault/a.md", "content" to "x").isError)
        assertEquals(emptyList(), vaultDir.list().orEmpty().toList())
    }

    /** A rename as AOSP's provider does it on storage that ignores case: a free name when the wanted one seems taken. */
    private fun ignoringCase(f: File, name: String): String {
        val taken = f.parentFile.list().orEmpty().any { it.equals(name, ignoreCase = true) }
        val got = if (taken) name.substringBeforeLast('.') + " (1)." + name.substringAfterLast('.') else name
        // By way of a third name: the disk the test runs on may ignore case too.
        val step = File(f.parentFile, "step").also { f.renameTo(it) }
        step.renameTo(File(f.parentFile, got))
        return got
    }

    @Test
    fun `a rename that only changes case gets the name asked for`() = runTest {
        vault("notes.md").writeText("n")
        storage.onRename = ::ignoringCase
        val result = run("move_path", "from" to "folders/vault/notes.md", "to" to "folders/vault/Notes.md")
        assertEquals("Moved folders/vault/notes.md → folders/vault/Notes.md.", result.content)
        assertEquals(listOf("Notes.md"), vaultDir.list().orEmpty().toList())
    }

    @Test
    fun `a rename the storage app gave another name says so and is recorded under it`() = runTest {
        vault("a.md").writeText("n")
        storage.onRename = { f, _ -> "b (1).md".also { f.renameTo(File(f.parentFile, it)) } }
        val result = run("move_path", "from" to "folders/vault/a.md", "to" to "folders/vault/b.md")
        assertFalse(result.isError, result.content)
        assertTrue("folders/vault/b (1).md" in result.content && "instead of 'b.md'" in result.content, result.content)
        assertEquals(listOf("folders/vault/a.md", "folders/vault/b (1).md"), recorded.map { it.path })
    }

    // ---- Text that isn't UTF-8

    private val latin = "Caf\u00e9 na esquina\nsegunda linha\n".toByteArray(Charsets.ISO_8859_1)

    @Test
    fun `a file that isn't UTF-8 is never rewritten by an edit`() = runTest {
        file("menu.txt").writeBytes(latin)
        vault("menu.txt").writeBytes(latin)
        for (path in listOf("menu.txt", "folders/vault/menu.txt")) {
            assertTrue("may not be UTF-8" in run("read_file", "path" to path).content)
            val edit = run("edit_file", "path" to path, "old_text" to "segunda", "new_text" to "terceira")
            assertTrue(edit.isError && "isn't UTF-8" in edit.content && "iconv" in edit.content, edit.content)
            // The text as read_file showed it has lost the letter too.
            val write = run("write_file", "path" to path, "content" to "Caf\uFFFD na esquina\n")
            assertTrue(write.isError && "isn't UTF-8" in write.content, write.content)
        }
        assertContentEquals(latin, file("menu.txt").readBytes())
        assertContentEquals(latin, vault("menu.txt").readBytes())
        assertTrue(ws.trashEntries().isEmpty())
        // Replacing all of it with new text is fine.
        assertFalse(run("write_file", "path" to "menu.txt", "content" to "Café\n").isError)
        assertEquals("Café\n", file("menu.txt").readText())
    }

    // ---- Writes that fail

    /** Writes half of what it's given, [times] times, then as usual: a disk that is full for a while. */
    private fun fullDisk(times: Int) {
        var left = times
        NoFollowFiles.opener = object : NoFollowOpener by JvmNoFollowOpener {
            override fun open(path: Path, create: Boolean): NoFollowOpener.Opened {
                val inner = JvmNoFollowOpener.open(path, create)
                if (left-- <= 0) return inner
                return object : NoFollowOpener.Opened by inner {
                    override fun replaceContent(bytes: ByteArray) {
                        inner.replaceContent(bytes.copyOf(bytes.size / 2))
                        throw IOException("No space left on device")
                    }

                    override fun stream() = throw IOException("No space left on device")
                }
            }
        }
    }

    @Test
    fun `a write that fails puts the earlier version back`() = runTest {
        file("a.md").writeText("first version")
        run("read_file", "path" to "a.md")
        fullDisk(times = 1)
        assertTrue("No space" in run("write_file", "path" to "a.md", "content" to "second").content)
        assertEquals("first version", file("a.md").readText())
        fullDisk(times = 1)
        assertTrue("No space" in run("edit_file", "path" to "a.md", "old_text" to "first", "new_text" to "second").content)
        assertEquals("first version", file("a.md").readText())
        assertTrue(ws.trashEntries().isEmpty() && recorded.isEmpty())
    }

    @Test
    fun `a write that fails for good is recorded with its earlier version`() = runTest {
        file("a.md").writeText("first version")
        run("read_file", "path" to "a.md")
        fullDisk(times = 2)
        val result = run("write_file", "path" to "a.md", "content" to "second")
        assertTrue(result.isError && "may be cut off" in result.content && "trash" in result.content, result.content)
        val change = recorded.single()
        assertEquals("first version", ws.trashPayload(change.beforeTrashId!!)!!.readText())
        // A new file cut off half-way is recorded as well, so it can be undone.
        recorded.clear()
        fullDisk(times = 1)
        assertTrue(run("write_file", "path" to "new.md", "content" to "text").isError)
        assertEquals(listOf("new.md" to false), recorded.map { it.path to it.existedBefore })
    }

    @Test
    fun `a write a storage app cuts off puts the earlier version back`() = runTest {
        vault("a.md").writeText("first version")
        run("read_file", "path" to "folders/vault/a.md")
        var fail = true
        storage.onWrite = { f, bytes ->
            f.writeBytes(if (fail) bytes.copyOf(2) else bytes)
            if (fail) { fail = false; throw DocTreeException(Problem.FAILED, "it stopped") }
        }
        assertTrue(run("edit_file", "path" to "folders/vault/a.md", "old_text" to "first", "new_text" to "second").isError)
        assertEquals("first version", vault("a.md").readText())
    }

    // ---- Links

    private fun link(path: String, target: String) = Files.createSymbolicLink(file(path).toPath(), File(target).toPath())

    @Test
    fun `deleting or moving a link leaves what it leads to`() = runTest {
        file("drafts").mkdirs()
        file("drafts/final.md").writeText("final")
        link("notes.md", "drafts/final.md")
        link("gone.md", "nowhere.md")
        link("dir", "drafts")
        assertEquals("Moved notes.md → n.md.", run("move_path", "from" to "notes.md", "to" to "n.md").content.replace("drafts/final.md", "n.md"))
        assertTrue(FileTrees.isLink(file("n.md")))
        for (path in listOf("n.md", "gone.md", "dir")) {
            val result = run("delete_path", "path" to path)
            assertTrue(!result.isError && "Moved the link $path" in result.content, result.content)
            assertFalse(FileTrees.exists(file(path)))
        }
        assertEquals("final", file("drafts/final.md").readText())
        val entry = ws.trashEntries().single { it.originalPath == "n.md" }
        assertFalse(entry.isDirectory)
        ws.restore(entry.id)
        assertTrue(FileTrees.isLink(file("n.md")))
        assertEquals("final", file("n.md").readText())
    }

    @Test
    fun `links a connected folder can't hold are counted, and one alone isn't moved there`() = runTest {
        file("site").mkdirs()
        file("site/a.md").writeText("a")
        link("site/b.md", "a.md")
        link("alone.md", "site/a.md")
        assertTrue("1 link wasn't copied" in run("copy_path", "from" to "site", "to" to "folders/vault/site").content)
        assertTrue("1 link wasn't copied" in run("move_path", "from" to "site", "to" to "folders/vault/site2").content)
        assertEquals("a", vault("site2/a.md").readText())
        assertEquals(TrashEntry.Reason.MOVED_AWAY, ws.trashEntries().single().reason)
        assertTrue("can't hold" in run("move_path", "from" to "alone.md", "to" to "folders/vault/alone.md").content)
        assertTrue(FileTrees.isLink(file("alone.md")))
    }

    @Test
    fun `restoring over a link replaces the link and leaves what it leads to`() = runTest {
        file("notes.md").writeText("mine")
        run("delete_path", "path" to "notes.md")
        file("other.md").writeText("other")
        link("notes.md", "other.md")
        ws.restore(ws.trashEntries().single().id)
        assertEquals("mine" to "other", file("notes.md").readText() to file("other.md").readText())
        assertFalse(FileTrees.isLink(file("notes.md")))
        val displaced = ws.trashEntries().single()
        assertEquals("notes.md" to TrashEntry.Reason.MOVED_OVER, displaced.originalPath to displaced.reason)
        assertTrue(FileTrees.isLink(File(tmp, "trash/${displaced.id}/payload")))
    }

    // ---- Large items from the trash

    private val large = ByteArray(11 * 1024 * 1024) { (it % 251).toByte() }

    @Test
    fun `Restore puts a file over 10 MB back, in a folder and on its own`() = runTest {
        box()
        vault("box/in/film.mp4").writeBytes(large)
        assertFalse(run("delete_path", "path" to "folders/vault/box").isError)
        ws.restore(ws.trashEntries().single().id)
        assertContentEquals(large, vault("box/in/film.mp4").readBytes())
        assertEquals("a", vault("box/a.md").readText())

        ws.emptyTrash()
        vault("film.mp4").writeBytes(large)
        assertFalse(run("delete_path", "path" to "folders/vault/film.mp4").isError)
        storage.streamed = false
        ws.restore(ws.trashEntries().single().id)
        assertContentEquals(large, vault("film.mp4").readBytes())
        assertTrue(storage.streamed, "the file was held in memory whole")
    }

    @Test
    fun `a folder with a large file comes back when the restore over it fails`() = runTest {
        box()
        run("delete_path", "path" to "folders/vault/box")
        val entry = ws.trashEntries().single()
        vault("box").mkdirs()
        vault("box/film.mp4").writeBytes(large)
        failWrites(times = 1)
        assertFailsWith<ToolException> { ws.restore(entry.id) }
        assertContentEquals(large, vault("box/film.mp4").readBytes())
        assertEquals(listOf("film.mp4"), vault("box").list().orEmpty().toList())
        assertEquals(listOf(entry.id), ws.trashEntries().map { it.id })
    }

    @Test
    fun `a copy into a connected folder keeps its limit`() = runTest {
        file("film.mp4").writeBytes(large)
        val result = run("copy_path", "from" to "film.mp4", "to" to "folders/vault/new/film.mp4")
        assertTrue(result.isError && "over 10 MB" in result.content, result.content)
        assertFalse(vault("new").exists())
    }

    // ---- Moves and copies that fail part way

    /** The storage app cuts off the next [times] writes, after [after] that work. */
    private fun failWrites(times: Int, after: Int = 0) {
        var count = 0
        storage.onWrite = { f, bytes ->
            val fails = count++ in after until after + times
            f.writeBytes(if (fails) bytes.copyOf(bytes.size / 2) else bytes)
            if (fails) throw DocTreeException(Problem.FAILED, "it stopped")
        }
    }

    private fun site() {
        file("site/in").mkdirs()
        file("site/a.md").writeText("new a")
        file("site/in/b.md").writeText("new b")
    }

    private suspend fun replaceBox() = withContext(ToolCallContext("chat", "call", 0, null, changeOwner = ChangeOwner("chat", "turn"))) {
        val args = mapOf("from" to JsonPrimitive("site"), "to" to JsonPrimitive("folders/vault/box"), "overwrite" to JsonPrimitive(true))
        runCatching { tools["move_path"]!!.execute(JsonObject(args)) }.exceptionOrNull()?.message.orEmpty()
    }

    @Test
    fun `a move that fails part way puts back what it replaced`() = runTest {
        box()
        site()
        failWrites(times = 1, after = 1)
        assertTrue("it stopped" in replaceBox())
        assertEquals("a" to "b", vault("box/a.md").readText() to vault("box/in/b.md").readText())
        assertEquals("new a" to "new b", file("site/a.md").readText() to file("site/in/b.md").readText())
        assertTrue(ws.trashEntries().isEmpty() && recorded.isEmpty())
    }

    @Test
    fun `a move that can't put back what it replaced records it and names the trash`() = runTest {
        box()
        site()
        failWrites(times = 100)
        val error = replaceBox()
        assertTrue("it stopped" in error && "'folders/vault/box'" in error && "workspace trash" in error, error)
        val change = recorded.single()
        assertEquals(Triple("folders/vault/box", true, true), Triple(change.path, change.existedBefore, change.isDirectory))
        assertEquals("a", File(ws.trashPayload(change.beforeTrashId!!)!!, "a.md").readText())
        assertEquals("new a", file("site/a.md").readText())
        assertFalse(vault("box").exists())
    }

    @Test
    fun `a move whose original can't be removed says so and records the copy`() = runTest {
        vault("a.md").writeText("text")
        storage.onDelete = { throw DocTreeException(Problem.REJECTED, "it didn't delete it") }
        val result = run("move_path", "from" to "folders/vault/a.md", "to" to "a.md")
        assertTrue(result.isError && "was copied to 'a.md'" in result.content && "couldn't be removed" in result.content, result.content)
        assertEquals("text" to "text", vault("a.md").readText() to file("a.md").readText())
        assertEquals(listOf("a.md" to false), recorded.map { it.path to it.existedBefore })
    }

    @Test
    fun `a failed copy clears what it made and nothing else`() = runTest {
        site()
        vault("out").mkdirs()
        var writes = 0
        storage.onWrite = { f, bytes ->
            f.writeBytes(bytes)
            // Another app saves a file in the new folder meanwhile.
            if (++writes == 2) { vault("out/site/theirs.md").writeText("theirs"); throw DocTreeException(Problem.FAILED, "it stopped") }
        }
        val result = run("copy_path", "from" to "site", "to" to "folders/vault/out/site")
        assertTrue(result.isError && "Part of it is at 'folders/vault/out/site'" in result.content, result.content)
        assertEquals(listOf("theirs.md"), vault("out/site").list().orEmpty().toList())
        assertEquals(listOf("folders/vault/out/site" to false), recorded.map { it.path to it.existedBefore })

        recorded.clear()
        failWrites(times = 1, after = 1)
        assertTrue(run("copy_path", "from" to "site", "to" to "folders/vault/deep/er/site").isError)
        assertFalse(vault("deep").exists())
        assertTrue(recorded.isEmpty())
    }

    @Test
    fun `a copy never writes into a file another app just made`() = runTest {
        site()
        storage.onCreate = { dir, name ->
            if (name == "in") File(dir, name).mkdir().also { File(dir, "in/b.md").writeText("theirs") } else File(dir, name).run { if (extension == "md") createNewFile() else mkdir() }
            name
        }
        val result = run("copy_path", "from" to "site", "to" to "folders/vault/site")
        assertTrue(result.isError && "left alone" in result.content, result.content)
        assertEquals("theirs", vault("site/in/b.md").readText())
        assertFalse(vault("site/a.md").exists())
    }

    @Test
    fun `a rename the storage app reports as failed after making it is a move`() = runTest {
        vault("a.md").writeText("n")
        storage.onRename = { f, name -> f.renameTo(File(f.parentFile, name)); throw DocTreeException(Problem.FAILED, "it stopped") }
        assertEquals("Moved folders/vault/a.md → folders/vault/b.md.", run("move_path", "from" to "folders/vault/a.md", "to" to "folders/vault/b.md").content)
        assertEquals(listOf("folders/vault/a.md", "folders/vault/b.md"), recorded.map { it.path })
        // One that didn't happen leaves everything, and no copy in the trash.
        ws.emptyTrash()
        storage.onRename = { _, _ -> throw DocTreeException(Problem.FAILED, "it stopped") }
        assertTrue(run("move_path", "from" to "folders/vault/b.md", "to" to "folders/vault/c.md").isError)
        assertEquals("n", vault("b.md").readText())
        assertTrue(ws.trashEntries().isEmpty())
    }

    @Test
    fun `a workspace move that has to copy and fails puts back what it replaced`() = runTest {
        site()
        link("site/0-first.md", "a.md")
        file("old").mkdirs()
        file("old/keep.md").writeText("keep")
        ws.renamer = { _, _ -> false }
        fullDisk(times = 1)
        val args = mapOf("from" to JsonPrimitive("site"), "to" to JsonPrimitive("old"), "overwrite" to JsonPrimitive(true))
        assertTrue("No space" in runCatching { tools["move_path"]!!.execute(JsonObject(args)) }.exceptionOrNull()?.message.orEmpty())
        assertEquals("keep", file("old/keep.md").readText())
        assertEquals(listOf("keep.md"), file("old").list().orEmpty().toList())
        assertEquals("new a" to "new b", file("site/a.md").readText() to file("site/in/b.md").readText())
        assertTrue(ws.trashEntries().isEmpty())
        // The same move with room for it, a script's mode included.
        file("site/run.sh").apply { writeText("true"); setExecutable(true) }
        tools["move_path"]!!.execute(JsonObject(args))
        assertEquals("new b", file("old/in/b.md").readText())
        assertTrue(file("old/run.sh").canExecute())
        assertTrue(FileTrees.isLink(file("old/0-first.md")))
        assertFalse(file("site").exists())
    }

    // ---- Names a listing can't be trusted with

    @Test
    fun `a folder that lists a name twice, or one that can't be used, is refused before anything changes`() = runTest {
        box()
        val odd = listOf<(DocEntry) -> List<DocEntry>>(
            { listOf(it, it) },
            { listOf(it.copy(name = "..")) },
            { listOf(it.copy(name = "x/../../y.md")) },
            { listOf(it.copy(name = "")) },
        )
        for (change in odd) {
            storage.onList = { dir, entries -> if (dir.name == "in") entries.flatMap(change) else entries }
            now += 60_000
            for (call in listOf("delete_path" to arrayOf("path" to "folders/vault/box"), "copy_path" to arrayOf("from" to "folders/vault/box", "to" to "out"), "move_path" to arrayOf("from" to "folders/vault/box", "to" to "out"))) {
                val result = run(call.first, *call.second)
                assertTrue(result.isError && "Nothing was changed" in result.content && "'folders/vault/box/in'" in result.content, result.content)
            }
        }
        assertEquals("a" to "b", vault("box/a.md").readText() to vault("box/in/b.md").readText())
        assertFalse(file("out").exists())
        assertTrue(ws.trashEntries().isEmpty() && recorded.isEmpty())
    }

    // ---- Listings

    @Test
    fun `a clock set back doesn't keep an old listing`() {
        val files = ws.connected!!
        val top = files.target("folders/vault")!!
        files.list(top)
        vault("synced.md").writeText("s")
        now -= 3_600_000
        assertEquals(listOf("synced.md"), files.list(top).map { it.name })
        assertTrue(ConnectedFiles.LISTING_TTL_MS > 0)
    }
}
