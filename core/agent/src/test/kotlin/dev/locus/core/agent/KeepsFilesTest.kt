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
import dev.locus.core.agent.tools.OwnWrites
import dev.locus.core.agent.tools.RestoreIncompleteException
import dev.locus.core.agent.tools.StopSignal
import dev.locus.core.agent.tools.TrashEntry
import dev.locus.core.agent.tools.TrashStore
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.agent.tools.workspaceTools
import dev.locus.core.model.ConnectedFolder
import dev.locus.core.model.FileTrees
import dev.locus.core.model.JvmNoFollowOpener
import dev.locus.core.model.NoFollowFiles
import dev.locus.core.model.NoFollowOpener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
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

        /** What reading a file gives. */
        var onOpen: ((File) -> InputStream)? = null

        /** How a file is listed. */
        var onEntry: ((DocEntry) -> DocEntry)? = null

        /** Why a listing isn't whole, when it isn't. */
        var incomplete: String? = null

        /** Whether this tree and another may be one inside the other. */
        var overlaps = false

        /** What asking that does. */
        var onAsk: (() -> Unit)? = null

        /** Whether the last write was given as a stream from a file, not as bytes held in memory. */
        var streamed = false

        private fun at(path: List<String>): File =
            path.fold(vaultDir) { d, p -> File(d, p) }.also { if (!it.exists()) throw DocTreeException(Problem.NOT_FOUND, "missing") }

        private fun entry(f: File) = DocEntry(f.name, f.isDirectory, if (f.isFile && sizes) f.length() else 0, f.lastModified()).let { e -> if (f.isFile) onEntry?.invoke(e) ?: e else e }
        override fun root() = entry(vaultDir)
        override fun list(path: List<String>) = at(path).let { d -> d.listFiles().orEmpty().map(::entry).let { onList?.invoke(d, it) ?: it } }
        override fun listAll(path: List<String>) = incomplete?.let { throw DocTreeException(Problem.FAILED, it) } ?: list(path)
        override fun mayHold(other: DocTree): Boolean {
            onAsk?.invoke()
            return overlaps
        }
        override fun open(path: List<String>): InputStream = at(path).let { f -> onOpen?.invoke(f) ?: f.inputStream() }
        override fun write(path: List<String>, content: InputStream) {
            streamed = (content as OwnWrites.Hashed).source !is java.io.ByteArrayInputStream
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
    private val second = ConnectedFolder("v2", "docs", "content://tree/docs")
    private val source = object : ConnectedFolderSource {
        override fun folders() = listOf(folder, second)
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
        ws.origins.of("") // Its record of files from outside is made on first use, apart from the write that fails.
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
    fun `a rename the storage app reports as failed after making it takes the mark along`() = runTest {
        fun mark(path: String) = ws.origins.of(ws.connected!!.target(path)!!.originKey)
        val docs = FileOrigin.of(FileOrigin.Kind.CONNECTOR, "docs")
        vault("in").mkdirs()
        vault("in/a.md").writeText("theirs")
        ws.origins.mark(ws.connected!!.target("folders/vault/in/a.md")!!.originKey, docs)
        val works: (File, String) -> String = { f, name -> f.renameTo(File(f.parentFile, name)); throw DocTreeException(Problem.FAILED, "it stopped") }
        storage.onRename = works
        assertFalse(run("move_path", "from" to "folders/vault/in/a.md", "to" to "folders/vault/in/b.md").isError)
        assertFalse(run("move_path", "from" to "folders/vault/in", "to" to "folders/vault/out").isError)
        assertEquals(listOf(null, null, docs), listOf("folders/vault/in/a.md", "folders/vault/in/b.md", "folders/vault/out/b.md").map(::mark))
        // One that didn't happen leaves the mark where it was.
        storage.onRename = { _, _ -> throw DocTreeException(Problem.FAILED, "it stopped") }
        assertTrue(run("move_path", "from" to "folders/vault/out/b.md", "to" to "folders/vault/out/c.md").isError)
        assertEquals(listOf(docs, null), listOf("folders/vault/out/b.md", "folders/vault/out/c.md").map(::mark))
        // A storage app that picks another name: the mark is there, not at the name asked for.
        storage.onRename = { f, _ -> "c (1).md".also { f.renameTo(File(f.parentFile, it)) } }
        run("move_path", "from" to "folders/vault/out/b.md", "to" to "folders/vault/out/c.md")
        assertEquals(listOf(null, docs), listOf("folders/vault/out/c.md", "folders/vault/out/c (1).md").map(::mark))
    }

    @Test
    fun `a file is known by its mark through another connection that holds it`() = runTest {
        fun key(path: String) = ws.connected!!.target(path)!!.originKey
        val docs = FileOrigin.of(FileOrigin.Kind.CONNECTOR, "docs")
        // As if "docs" were the folder Vault/notes, or one around it.
        ws.origins.mark(key("folders/vault/notes/in/a.md"), docs)
        assertEquals(null, ws.origins.of(key("folders/docs/in/a.md")))
        storage.overlaps = true
        val seen = Workspace(File(tmp, "files/workspace"), File(tmp, "other"), connectedFolders = source).also { it.origins.mark(key("folders/vault/notes/in/a.md"), docs) }.origins
        assertEquals(docs, seen.of(key("folders/docs/in/a.md")))
        assertEquals(docs, seen.of(key("folders/docs/a.md")))
        listOf("folders/docs/in/b.md", "folders/docs/b/a.md", "folders/docs/in").forEach { assertEquals(null, seen.of(key(it)), it) }
        assertEquals(null, seen.of("in/a.md"))
        // Going the other way, and a folder's record.
        seen.mark(key("folders/docs/sub") + "/", docs)
        assertEquals(docs, seen.of(key("folders/vault/notes/sub/c.md")))
    }

    @Test
    fun `a mark known through another connection goes along with a move`() = runTest {
        fun key(path: String) = ws.connected!!.target(path)!!.originKey
        val docs = FileOrigin.of(FileOrigin.Kind.CONNECTOR, "docs")
        vault("in").mkdirs()
        vault("in/a.md").writeText("theirs")
        storage.overlaps = true
        ws.origins.mark(key("folders/vault/notes/in/a.md"), docs)
        assertFalse(run("move_path", "from" to "folders/docs/in/a.md", "to" to "folders/docs/in/b.md").isError)
        assertEquals(docs, ws.origins.of(key("folders/docs/in/b.md")))
        assertFalse(run("move_path", "from" to "folders/docs/in/b.md", "to" to "b.md").isError)
        assertEquals(docs, ws.origins.of("b.md"))
    }

    @Test
    fun `two folders count as overlapping until the storage app says, and it is asked again`() {
        fun key(path: String) = ws.connected!!.target(path)!!.originKey
        val docs = FileOrigin.of(FileOrigin.Kind.CONNECTOR, "docs")
        ws.origins.mark(key("folders/vault/notes/in/a.md"), docs)
        // One that never answers holds nothing up for long.
        val answer = java.util.concurrent.CountDownLatch(1)
        storage.onAsk = { answer.await(); throw DocTreeException(Problem.FAILED, "it stopped") }
        val asked = java.util.concurrent.FutureTask { List(20) { ws.origins.of(key("folders/docs/in/a.md")) } }
        Thread(asked).start()
        val seen = runCatching { asked.get(10, java.util.concurrent.TimeUnit.SECONDS) }
        answer.countDown()
        assertEquals(List(20) { docs }, seen.getOrThrow())
        // One that fails: the same.
        now += 60_000
        assertEquals(docs, ws.origins.of(key("folders/docs/in/a.md")))
        // Its answer is asked for again after a while, and kept.
        storage.onAsk = null
        now += 60_000
        assertEquals(null, ws.origins.of(key("folders/docs/in/a.md")))
        storage.onAsk = { throw DocTreeException(Problem.FAILED, "it stopped") }
        now += 60_000
        assertEquals(null, ws.origins.of(key("folders/docs/in/a.md")))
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

    @Test
    fun `a copy that fails leaves no record of where its content came from`() = runTest {
        site()
        ws.origins.mark("site/a.md", FileOrigin.of(FileOrigin.Kind.AGENT))
        fullDisk(times = 1)
        val args = mapOf("from" to JsonPrimitive("site/a.md"), "to" to JsonPrimitive("copy.md"))
        assertTrue(runCatching { tools["copy_path"]!!.execute(JsonObject(args)) }.isFailure)
        assertFalse(file("copy.md").exists())
        assertEquals(listOf(true, false), listOf("site/a.md", "copy.md").map { ws.origins.of(it) != null })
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
                assertTrue(result.isError && "Locus can't be sure" in result.content && "'folders/vault/box/in'" in result.content, result.content)
            }
        }
        assertEquals("a" to "b", vault("box/a.md").readText() to vault("box/in/b.md").readText())
        assertFalse(file("out").exists())
        assertTrue(ws.trashEntries().isEmpty() && recorded.isEmpty())
    }

    private suspend fun moveOver(from: String, to: String): ToolResult = try {
        withContext(ToolCallContext("chat", "call", 0, null, changeOwner = ChangeOwner("chat", "turn"))) {
            tools["move_path"]!!.execute(JsonObject(mapOf("from" to JsonPrimitive(from), "to" to JsonPrimitive(to), "overwrite" to JsonPrimitive(true))))
        }
    } catch (e: ToolException) {
        ToolResult.error(e.message.orEmpty())
    }

    @Test
    fun `an item is never moved over a folder it is in`() = runTest {
        for (root in listOf(vaultDir, ws.base)) File(root, "notes/notes").apply { mkdirs(); File(this, "a.md").writeText("a") }
        for (path in listOf("folders/vault/notes", "notes")) {
            for (inner in listOf("$path/notes", "$path/notes/a.md")) {
                val result = moveOver(inner, path)
                assertTrue(result.isError && "is inside '$path'" in result.content, result.content)
                assertTrue("already exists" in run("copy_path", "from" to inner, "to" to path).content)
            }
        }
        assertEquals("a" to "a", vault("notes/notes/a.md").readText() to file("notes/notes/a.md").readText())
        assertTrue(ws.trashEntries().isEmpty() && recorded.isEmpty())
    }

    @Test
    fun `a folder that can't be copied is refused before what it would replace goes`() = runTest {
        box()
        vault("out").mkdirs()
        vault("out/keep.md").writeText("keep")
        storage.onList = { dir, entries -> if (dir.name == "in") entries.flatMap { listOf(it, it) } else entries }
        var deletes = 0
        storage.onDelete = { deletes++ }
        assertTrue("twice" in moveOver("folders/vault/box/in", "folders/vault/out").content)
        assertEquals("keep" to 0, vault("out/keep.md").readText() to deletes)
        assertTrue(ws.trashEntries().isEmpty())
    }

    @Test
    fun `what a move replaced comes back when the source can't be read right after`() = runTest {
        box()
        vault("out").mkdirs()
        vault("out/keep.md").writeText("keep")
        var gone = false
        storage.onDelete = { f -> f.deleteRecursively(); gone = true; now += 10_000 }
        storage.onList = { dir, entries -> if (gone && dir.name == "box") { gone = false; throw DocTreeException(Problem.FAILED, "it stopped") } else entries }
        val result = moveOver("folders/vault/box/in", "folders/vault/out")
        assertTrue(result.isError && "it stopped" in result.content, result.content)
        assertEquals("keep" to "b", vault("out/keep.md").readText() to vault("box/in/b.md").readText())
        assertTrue(recorded.isEmpty() && ws.trashEntries().isEmpty())
    }

    @Test
    fun `a pipe is neither copied nor moved by a copy, and what it would replace stays`() = runTest {
        assertEquals(0, ProcessBuilder("mkfifo", file("pipe").path).start().waitFor())
        file("old.md").writeText("old")
        vault("old.md").writeText("old")
        assertTrue("socket or pipe" in run("copy_path", "from" to "pipe", "to" to "copy").content)
        assertFalse(FileTrees.exists(file("copy")))
        ws.renamer = { _, _ -> false }
        for (to in listOf("old.md", "folders/vault/old.md")) assertTrue("socket or pipe" in moveOver("pipe", to).content)
        assertEquals("old" to "old", file("old.md").readText() to vault("old.md").readText())
        assertTrue(FileTrees.exists(file("pipe")) && ws.trashEntries().isEmpty())
    }

    // ---- Storage apps that lose something without an error

    @Test
    fun `Restore keeps the copy when what the storage app shows isn't all of it`() = runTest {
        for (sizes in listOf(true, false)) {
            box()
            run("delete_path", "path" to "folders/vault/box")
            storage.sizes = sizes
            storage.onWrite = { f, bytes -> f.writeBytes(if (f.name == "b.md") ByteArray(0) else bytes) }
            val entry = ws.trashEntries().single()
            val error = assertFailsWith<RestoreIncompleteException> { ws.restore(entry.id) }
            assertTrue("couldn't confirm" in error.message.orEmpty() && "stays in the workspace trash" in error.message.orEmpty(), error.message)
            assertEquals("a", vault("box/a.md").readText())
            assertEquals("b", File(ws.trashPayload(entry.id)!!, "in/b.md").readText())
            ws.emptyTrash()
            storage.onWrite = null
        }
    }

    @Test
    fun `what a move put back is kept in the trash too when it isn't whole`() = runTest {
        box()
        site()
        var writes = 0
        storage.onWrite = { f, bytes ->
            if (++writes == 1) throw DocTreeException(Problem.FAILED, "it stopped")
            f.writeBytes(bytes.copyOf(bytes.size - 1))
        }
        val error = replaceBox()
        assertTrue("workspace trash" in error, error)
        assertEquals("b", File(ws.trashPayload(recorded.single().beforeTrashId!!)!!, "in/b.md").readText())
    }

    @Test
    fun `nothing is deleted or overwritten after a read that ended early`() = runTest {
        vault("a.md").writeText("all of it")
        run("read_file", "path" to "folders/vault/a.md")
        for (sizes in listOf(true, false)) {
            storage.sizes = sizes
            for (call in listOf(listOf("delete_path"), listOf("write_file"))) {
                var opened = 0
                storage.onOpen = { f -> if (++opened == 1) f.readBytes().copyOf(3).inputStream() else f.inputStream() }
                val result = if (call[0] == "delete_path") run("delete_path", "path" to "folders/vault/a.md") else ws.connected!!.runCatching { backup(target("folders/vault/a.md")!!, TrashEntry.Reason.OVERWRITTEN) }.exceptionOrNull().let { ToolResult.error(it?.message.orEmpty()) }
                assertTrue(result.isError && "couldn't read all" in result.content, result.content)
                assertEquals("all of it", vault("a.md").readText())
                assertTrue(ws.trashEntries().isEmpty())
            }
        }
    }

    @Test
    fun `sizes are compared without reading a file again`() = runTest {
        vault("film.mp4").writeBytes(large)
        var opened = 0
        storage.onOpen = { f -> opened++; f.inputStream() }
        assertFalse(run("delete_path", "path" to "folders/vault/film.mp4").isError)
        ws.restore(ws.trashEntries().single().id)
        assertEquals(1, opened)
        assertContentEquals(large, vault("film.mp4").readBytes())
    }

    // ---- Other apps that write meanwhile

    @Test
    fun `a folder that changes while it is copied isn't deleted`() = runTest {
        val changes = listOf<() -> Unit>(
            { vault("box/in/new.md").writeText("new") },
            { vault("box/a.md").apply { writeText("z"); setLastModified(5_000_000) } },
            { vault("box/in/sub").mkdirs() },
        )
        for (change in changes) {
            vaultDir.listFiles()!!.forEach { it.deleteRecursively() }
            box()
            var changed = false
            storage.onOpen = { f -> f.readBytes().inputStream().also { if (!changed) { changed = true; change() } } }
            val result = run("delete_path", "path" to "folders/vault/box")
            assertTrue(result.isError && "changed while it was copied" in result.content, result.content)
            assertTrue(vault("box/in/b.md").exists() && ws.trashEntries().isEmpty())
        }
    }

    @Test
    fun `a file added after a move copied the folder keeps the original`() = runTest {
        box()
        var opened = 0
        storage.onOpen = { f -> f.readBytes().inputStream().also { if (++opened == 2) vault("box/late.md").writeText("late") } }
        val result = run("move_path", "from" to "folders/vault/box", "to" to "box")
        assertTrue(result.isError && "was copied to 'box'" in result.content && "changed while it was copied" in result.content && "Try again" !in result.content, result.content)
        assertEquals("late" to "b", vault("box/late.md").readText() to file("box/in/b.md").readText())
        assertEquals(listOf("box" to false), recorded.map { it.path to it.existedBefore })
        assertTrue(ws.trashEntries().isEmpty())
    }

    @Test
    fun `clearing a failed copy leaves a file another app changed since`() = runTest {
        site()
        var writes = 0
        storage.onWrite = { f, bytes ->
            f.writeBytes(bytes)
            if (++writes == 2) { vault("site/a.md").writeText("edited by them"); throw DocTreeException(Problem.FAILED, "it stopped") }
        }
        val result = run("copy_path", "from" to "site", "to" to "folders/vault/site")
        assertTrue(result.isError && "Part of it is at 'folders/vault/site'" in result.content, result.content)
        assertEquals("edited by them", vault("site/a.md").readText())
        assertFalse(vault("site/in").exists())
    }

    @Test
    fun `a move stopped half-way through records what it did`() = runBlocking {
        vault("a.md").writeText("a")
        val writing = java.util.concurrent.CountDownLatch(1)
        val stopped = java.util.concurrent.CountDownLatch(1)
        var waitedOn = true
        storage.onOpen = { f -> writing.countDown(); stopped.await(); waitedOn = StopSignal.pause(600_000); f.inputStream() }
        // Like the app's own, this recorder waits for a database.
        val slow = ToolRegistry(workspaceTools(ws, changes = ChangeRecorder { yield(); recorded += it }))
        val job = launch(Dispatchers.Default + ToolCallContext("chat", "call", 0, null, changeOwner = ChangeOwner("chat", "turn"))) {
            slow["move_path"]!!.execute(JsonObject(mapOf("from" to JsonPrimitive("folders/vault/a.md"), "to" to JsonPrimitive("a.md"))))
        }
        writing.await()
        job.cancel()
        stopped.countDown()
        job.join()
        assertEquals("a", file("a.md").readText())
        assertEquals(listOf("folders/vault/a.md", "a.md"), recorded.map { it.path })
        assertFalse(waitedOn, "a wait for the storage app ends with the stop")
    }

    // ---- Storage apps that list sizes and times late, or wrong

    @Test
    fun `a file listed with its old size after an edit can be edited, moved and deleted`() = runTest {
        vault("a.md").writeText("the first, longer version")
        // The size stays the first one's, as while a cloud app uploads.
        storage.onEntry = { it.copy(size = 25) }
        run("read_file", "path" to "folders/vault/a.md")
        for (text in listOf("second", "3rd")) {
            val result = run("write_file", "path" to "folders/vault/a.md", "content" to text)
            assertFalse(result.isError, result.content)
        }
        assertEquals(listOf("second", "the first, longer version"), ws.trashEntries().map { ws.trashPayload(it.id)!!.readText() }.sorted())
        for (call in listOf(
            run("move_path", "from" to "folders/vault/a.md", "to" to "folders/vault/b.md"),
            run("make_directory", "path" to "folders/vault/in"),
            run("move_path", "from" to "folders/vault/b.md", "to" to "folders/vault/in/b.md"),
            run("delete_path", "path" to "folders/vault/in/b.md"),
        )) assertFalse(call.isError, call.content)
        ws.restore(ws.trashEntries().first { it.originalPath == "folders/vault/in/b.md" }.id)
        assertEquals("3rd", vault("in/b.md").readText())
    }

    @Test
    fun `a size that is always wrong doesn't stop a delete, unless the file may not have been read to its end`() = runTest {
        vault("a.md").writeText("all of it")
        storage.onEntry = { it.copy(size = 3) }
        assertFalse(run("delete_path", "path" to "folders/vault/a.md").isError)
        assertEquals("all of it", ws.trashPayload(ws.trashEntries().single().id)!!.readText())
        ws.emptyTrash()

        vault("a.md").writeText("all of it")
        storage.onEntry = { it.copy(size = 300) }
        assertTrue("couldn't read all" in run("delete_path", "path" to "folders/vault/a.md").content)

        // Read short every time, with the right size listed; then once, with an old one.
        storage.onEntry = null
        storage.onOpen = { f -> f.readBytes().copyOf(3).inputStream() }
        assertTrue("couldn't read all" in run("delete_path", "path" to "folders/vault/a.md").content)
        var opened = 0
        storage.onEntry = { it.copy(size = 2) }
        storage.onOpen = { f -> if (++opened == 1) f.readBytes().copyOf(3).inputStream() else f.inputStream() }
        assertTrue("couldn't read all" in run("delete_path", "path" to "folders/vault/a.md").content)
        assertEquals("all of it", vault("a.md").readText())
        assertTrue(ws.trashEntries().isEmpty())
    }

    @Test
    fun `when every listing gives another time, a file's bytes decide and a folder is refused`() = runTest {
        box()
        var time = 1L
        storage.onEntry = { it.copy(modified = time++) }
        assertFalse(run("move_path", "from" to "folders/vault/box/a.md", "to" to "a.md").isError)
        assertEquals("a", file("a.md").readText())
        assertFalse(run("delete_path", "path" to "folders/vault/box/in/b.md").isError)

        vault("box/c.md").writeText("c")
        assertTrue("changed while it was copied" in run("delete_path", "path" to "folders/vault/box").content)
        // Changed for real, to something as long: right after the trash copy was read, or the move's own copy.
        for (call in listOf("delete_path", "move_path")) {
            var opened = 0
            vault("box/c.md").writeText("c")
            storage.onOpen = { f -> f.readBytes().inputStream().also { if (++opened == 1) f.writeText("d") } }
            val args = if (call == "delete_path") arrayOf("path" to "folders/vault/box/c.md") else arrayOf("from" to "folders/vault/box/c.md", "to" to "c.md")
            val result = run(call, *args)
            assertTrue(result.isError && "changed while it was copied" in result.content, result.content)
            assertTrue(vault("box/c.md").exists())
        }
    }

    // ---- What a move left at its destination

    @Test
    fun `a move whose copy isn't whole says that the whole one is in Trash`() = runTest {
        site()
        storage.onWrite = { f, bytes -> f.writeBytes(if (f.name == "a.md") ByteArray(0) else bytes) }
        val result = run("move_path", "from" to "site", "to" to "folders/vault/site")
        assertTrue(result.isError && "The whole copy is in the workspace trash" in result.content, result.content)
        assertEquals(listOf("folders/vault/site"), recorded.map { it.path })
        val kept = ws.trashEntries().single()
        assertTrue(File(ws.trashPayload(kept.id)!!, "a.md").length() > 0)
    }

    @Test
    fun `a move is done when only links were left out, or when the storage app can't be asked`() = runTest {
        site()
        link("site/link", file("site/a.md").path)
        val result = run("move_path", "from" to "site", "to" to "folders/vault/site")
        assertTrue(!result.isError && "1 link wasn't copied" in result.content, result.content)

        file("b.md").writeText("b")
        ws.mover = { from, to -> TrashStore.move(from, to); storage.incomplete = "it is still loading" }
        assertFalse(run("move_path", "from" to "b.md", "to" to "folders/vault/b.md").isError)
    }

    // ---- What the messages name

    @Test
    fun `a restore that can't be confirmed names what it replaced too`() = runTest {
        vault("a.md").writeText("old")
        run("delete_path", "path" to "folders/vault/a.md")
        vault("a.md").writeText("new")
        storage.onWrite = { f, _ -> f.writeText("") }
        val error = assertFailsWith<RestoreIncompleteException> { ws.restore(ws.trashEntries().single().id) }
        assertTrue("So does what was there before" in error.message.orEmpty(), error.message)
        assertEquals(setOf("old", "new"), ws.trashEntries().map { ws.trashPayload(it.id)!!.readText() }.toSet())
    }

    @Test
    fun `an item made under another name is mentioned when it stays`() = runTest {
        storage.onCreate = { dir, name -> "$name (1)".also { File(dir, it).createNewFile() } }
        assertFalse("left it there" in run("write_file", "path" to "folders/vault/a.md", "content" to "x").content)
        storage.onDelete = { throw DocTreeException(Problem.REJECTED, "no") }
        for ((tool, args) in listOf("write_file" to arrayOf("path" to "folders/vault/a.md", "content" to "x"), "make_directory" to arrayOf("path" to "folders/vault/b"))) {
            val result = run(tool, *args)
            assertTrue("(1)' may be an empty item it made just now" in result.content, result.content)
        }
    }

    // ---- Creates that fail after making the item

    @Test
    fun `an empty item a failed create left is cleared, and anything else is named`() = runTest {
        storage.onCreate = { dir, name -> File(dir, name).run { if (extension == "md") createNewFile() else mkdir() }; throw DocTreeException(Problem.FAILED, "it stopped") }
        assertTrue(run("write_file", "path" to "folders/vault/a.md", "content" to "x").isError)
        assertTrue(run("make_directory", "path" to "folders/vault/dir").isError)
        assertEquals(emptyList(), vaultDir.list().orEmpty().toList())

        storage.onCreate = { dir, name -> File(dir, name).writeText("theirs"); throw DocTreeException(Problem.FAILED, "it stopped") }
        val result = run("write_file", "path" to "folders/vault/a.md", "content" to "x")
        assertTrue("Something is at 'folders/vault/a.md'" in result.content, result.content)
        assertEquals("theirs", vault("a.md").readText())
    }

    @Test
    fun `a file missing from an incomplete listing isn't taken for one a failed create left`() = runTest {
        vault("a.md").createNewFile()
        storage.incomplete = "it is still loading"
        storage.onList = { _, entries -> entries.filter { it.name != "a.md" } }
        storage.onCreate = { _, _ ->
            storage.incomplete = null
            storage.onList = null
            throw DocTreeException(Problem.REJECTED, "it exists")
        }
        val result = run("write_file", "path" to "folders/vault/a.md", "content" to "x")
        assertTrue(result.isError && "Something is at 'folders/vault/a.md'" in result.content, result.content)
        assertTrue(vault("a.md").exists())
    }

    // ---- Listings that aren't whole, folders in one another, and errors that name the right file

    @Test
    fun `an incomplete listing can be read, but nothing is deleted, moved or copied from it`() = runTest {
        box()
        storage.incomplete = "it is still loading"
        assertTrue("a.md" in run("list_files", "path" to "folders/vault/box").content)
        for (call in listOf("delete_path" to arrayOf("path" to "folders/vault/box"), "copy_path" to arrayOf("from" to "folders/vault/box", "to" to "out"), "move_path" to arrayOf("from" to "folders/vault/box", "to" to "out"))) {
            val result = run(call.first, *call.second)
            assertTrue(result.isError && "still loading" in result.content, result.content)
        }
        assertEquals("b", vault("box/in/b.md").readText())
        assertTrue(ws.trashEntries().isEmpty() && !file("out").exists())
    }

    @Test
    fun `connected folders that may be one inside the other aren't moved or copied between`() = runTest {
        box()
        storage.overlaps = true
        for (result in listOf(moveOver("folders/vault/box/in", "folders/docs/box"), run("copy_path", "from" to "folders/vault/box/in", "to" to "folders/docs/new"))) {
            assertTrue(result.isError && "one inside the other" in result.content, result.content)
        }
        assertEquals("b", vault("box/in/b.md").readText())
        assertFalse(run("copy_path", "from" to "folders/vault/box/in", "to" to "folders/vault/new").isError)
    }

    @Test
    fun `an error reading the source names the source`() = runTest {
        vault("a.md").writeText("a")
        storage.onOpen = { object : InputStream() { override fun read() = throw IOException("the card was pulled out") } }
        for (to in listOf("copy.md", "folders/vault/copy.md")) {
            val result = run("copy_path", "from" to "folders/vault/a.md", "to" to to)
            assertTrue("Couldn't read 'folders/vault/a.md': the card was pulled out" in result.content, result.content)
        }
    }

    @Test
    fun `moving by a copy leaves a file named like its temporary one`() {
        file("a.md").writeText("a")
        file("b.md.partial").writeText("mine")
        TrashStore.move(file("a.md"), file("b.md")) { _, _ -> false }
        assertEquals("a" to "mine", file("b.md").readText() to file("b.md.partial").readText())
        assertEquals(setOf("b.md", "b.md.partial"), ws.base.list().orEmpty().filter { "b.md" in it }.toSet())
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
