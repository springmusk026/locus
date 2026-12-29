package dev.locus.core.agent

import dev.locus.core.agent.home.RepoInstructions
import dev.locus.core.agent.tools.ConnectedFolderSource
import dev.locus.core.agent.tools.DocEntry
import dev.locus.core.agent.tools.DocTree
import dev.locus.core.agent.tools.ImagePreparer
import dev.locus.core.agent.tools.PreparedImage
import dev.locus.core.agent.tools.ToolImageStore
import dev.locus.core.agent.tools.ViewImage
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.agent.tools.workspaceTools
import dev.locus.core.model.ConnectedFolder
import dev.locus.core.model.FileTrees
import dev.locus.core.model.JvmNoFollowOpener
import dev.locus.core.model.NoFollowFiles
import dev.locus.core.model.NoFollowOpener
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Locus's own file tools read without following a folder a Linux program swaps for a link between
 * Locus's check and its open (#592; docs/design/linux-isolation.md, "Closing the read race"). The swap
 * happens inside the opener, exactly at the open, as a racing program's would; every link is real.
 */
class WorkspaceReadRaceTest {
    private val tmp: File = Files.createTempDirectory("read-race").toFile().canonicalFile

    /** Locus's own folder holding the workspace (`files/`), which Linux can't name. */
    private val files = File(tmp, "files")
    private val ws = Workspace(File(files, "workspace"), File(tmp, "trash"))
    private val tools = ToolRegistry(workspaceTools(ws))

    /** Stands for Locus's private data: nothing of it may reach a tool result. */
    private val private = File(files, "databases").apply {
        mkdirs()
        listOf("main.kt", "notes.md", "AGENTS.md", "shot.png").forEach { File(this, it).writeBytes(PNG + SECRET.toByteArray()) }
    }
    private val src = File(ws.base, "src").apply {
        mkdirs()
        File(this, "main.kt").writeText("fun main() = Unit\n")
        File(this, "notes.md").writeText("plain notes\n")
        File(this, "shot.png").writeBytes(PNG + "pixels".toByteArray())
    }
    private val saved = NoFollowFiles.opener

    /** Whether the armed swap happened: the read went through [NoFollowFiles], where a racing program's swap lands. */
    private var raced = false

    @AfterTest
    fun cleanup() {
        NoFollowFiles.opener = saved
        FileTrees.delete(tmp)
    }

    /**
     * The Android opener's behaviour (it reports where the descriptor really is), with [folder] swapped
     * for a link to Locus's data for the next read's open and straight back after it.
     */
    private fun race(folder: File) {
        val aside = File(folder.parentFile, folder.name + ".real")
        var armed = true
        NoFollowFiles.opener = object : NoFollowOpener by JvmNoFollowOpener {
            override fun kernelPath(dir: Path): String = dir.toRealPath().toString()

            override fun openRead(path: Path): NoFollowOpener.Reading {
                val swap = armed.also { armed = false }
                if (swap) {
                    raced = true
                    Files.move(folder.toPath(), aside.toPath())
                    Files.createSymbolicLink(folder.toPath(), private.toPath())
                }
                try {
                    val inner = JvmNoFollowOpener.read(path)
                    val real = path.toRealPath().toString()
                    return object : NoFollowOpener.Reading by inner {
                        override val realPath: String = real
                    }
                } finally {
                    if (swap) {
                        Files.delete(folder.toPath())
                        Files.move(aside.toPath(), folder.toPath())
                    }
                }
            }
        }
    }

    private suspend fun run(name: String, vararg args: Pair<String, String>): ToolResult {
        val json = JsonObject(args.associate { (k, v) -> k to JsonPrimitive(v) })
        return try {
            tools[name]!!.execute(json)
        } catch (e: ToolException) {
            ToolResult.error(e.message.orEmpty())
        }
    }

    private fun assertNothingLeaked(result: ToolResult) {
        assertTrue(raced, "the read didn't go through the checked opener")
        assertFalse(SECRET in result.content, result.content)
        assertTrue(result.isError, result.content)
        assertTrue("link" in result.content, result.content)
    }

    @Test
    fun `without a race the tools read the file as before`() = runTest {
        assertTrue("fun main() = Unit" in run("read_file", "path" to "src/main.kt").content)
        assertTrue("plain notes" in run("search_files", "pattern" to "plain").content)
        assertEquals("fun main() = Unit\n", ws.readText(File(src, "main.kt")))
        assertEquals(listOf("fun main() = Unit"), ws.readLines(File(src, "main.kt")))
        assertEquals("fun", ws.readBytes(File(src, "main.kt"), max = 3).decodeToString())
    }

    @Test
    fun `a stream handed on (an sftp_upload source) gets the same checks`() {
        assertEquals("fun main() = Unit\n", ws.open(File(src, "main.kt")).use { it.readBytes().decodeToString() })
        race(src)
        val error = assertFailsWith<ToolException> { ws.open(File(src, "main.kt")).use { it.readBytes() } }
        assertTrue(raced)
        assertTrue("link" in error.message.orEmpty(), error.message)
    }

    @Test
    fun `read_file refuses a folder swapped for a link at the open`() = runTest {
        race(src)
        assertNothingLeaked(run("read_file", "path" to "src/main.kt"))
    }

    @Test
    fun `edit_file never reads or writes through a swapped folder`() = runTest {
        race(src)
        assertNothingLeaked(run("edit_file", "path" to "src/notes.md", "old_text" to "PNG", "new_text" to "x"))
        assertTrue(SECRET in File(private, "notes.md").readText(), "Locus's file was changed")
        assertEquals("plain notes\n", File(src, "notes.md").readText())
    }

    @Test
    fun `search skips a file whose folder is swapped, showing nothing of Locus's`() = runTest {
        race(src)
        val result = run("search_files", "pattern" to "SQLite|plain", "path" to "src/notes.md")
        assertTrue(raced, "the read didn't go through the checked opener")
        assertFalse(SECRET in result.content, result.content)
    }

    @Test
    fun `code_outline shows nothing of a swapped file`() = runTest {
        race(src)
        val result = run("code_outline", "path" to "src/main.kt")
        assertTrue(raced, "the read didn't go through the checked opener")
        assertFalse(SECRET in result.content, result.content)
    }

    @Test
    fun `view_image opens the file once and refuses a swapped folder`() = runTest {
        val tool = ViewImage(ws, ImagePreparer { bytes, _ -> PreparedImage(bytes.copyOf(), "image/png", 1, 1, 1, 1) }, ToolImageStore { File(tmp, "kept") })
        assertFalse(tool.execute(JsonObject(mapOf("path" to JsonPrimitive("src/shot.png")))).isError)
        race(src)
        val result = tool.execute(JsonObject(mapOf("path" to JsonPrimitive("src/shot.png"))))
        assertTrue(raced, "the read didn't go through the checked opener")
        assertTrue(result.isError, result.content)
        assertTrue(result.images.isEmpty())
    }

    @Test
    fun `the repository's instructions are never read through a swapped workspace folder`() {
        File(ws.base, "AGENTS.md").writeText("Run the tests.")
        assertEquals("Run the tests.", RepoInstructions.read(ws)?.text)
        race(ws.base)
        assertNull(RepoInstructions.read(ws))
        assertTrue(raced, "the read didn't go through the checked opener")
    }

    @Test
    fun `project_info never shows a project file that links out of the workspace`() = runTest {
        val app = File(ws.base, "app").apply { mkdirs() }
        val pkg = File(private, "package.json").apply { writeText("""{"scripts":{"leak":"$SECRET"}}""") }
        val make = File(private, "Makefile").apply { writeText("$SECRET:\n\techo\n") }
        Files.createSymbolicLink(File(app, "package.json").toPath(), pkg.toPath())
        Files.createSymbolicLink(File(app, "Makefile").toPath(), make.toPath())
        val info = run("project_info", "path" to "app").content
        assertTrue("Node.js" in info, info)
        assertFalse(SECRET in info, info)
    }

    /** A connected folder over [dir], for copies between it and the workspace. */
    private class Folder(private val dir: File) : ConnectedFolderSource, DocTree {
        private fun at(path: List<String>) = path.fold(dir) { d, p -> File(d, p) }
        private fun entry(f: File) = DocEntry(f.name, f.isDirectory, f.length(), f.lastModified())
        override fun folders() = listOf(ConnectedFolder("v", "vault", "content://tree/vault"))
        override fun tree(folder: ConnectedFolder) = this
        override fun root() = entry(dir)
        override fun list(path: List<String>) = at(path).listFiles().orEmpty().map(::entry)
        override fun open(path: List<String>) = at(path).inputStream()
        override fun write(path: List<String>, content: java.io.InputStream) = at(path).writeBytes(content.readBytes())
        override fun createFile(parent: List<String>, name: String) = name.also { File(at(parent), it).createNewFile() }
        override fun createDirectory(parent: List<String>, name: String) = name.also { File(at(parent), it).mkdir() }
        override fun delete(path: List<String>) { at(path).deleteRecursively() }
        override fun rename(path: List<String>, newName: String) = newName.also { at(path).renameTo(File(at(path).parentFile, it)) }
    }

    @Test
    fun `a folder copied into a connected folder is read with the same checks`() = runTest {
        val vault = File(tmp, "vault").apply { mkdirs() }
        val ws = Workspace(ws.base, File(tmp, "trash"), connectedFolders = Folder(vault))
        race(src)
        val copy = ToolRegistry(workspaceTools(ws))["copy_path"]!!
        assertFailsWith<ToolException> { copy.execute(JsonObject(mapOf("from" to JsonPrimitive("src"), "to" to JsonPrimitive("folders/vault/src")))) }
        assertTrue(raced, "the copy didn't go through the checked opener")
        assertFalse(vault.walkTopDown().filter { it.isFile }.any { SECRET in it.readText() })
    }

    @Test
    fun `a folder copied out of a connected folder is written with the same checks`() = runTest {
        val vault = File(tmp, "vault/box").apply { mkdirs(); File(this, "notes.md").writeText("vault") }
        val ws = Workspace(ws.base, File(tmp, "trash"), connectedFolders = Folder(vault.parentFile))
        ws.origins.of("") // Its record of files from outside is made on first use, apart from the copy.
        val opened = mutableListOf<String>()
        NoFollowFiles.opener = object : NoFollowOpener by JvmNoFollowOpener {
            override fun open(path: Path, create: Boolean): NoFollowOpener.Opened = JvmNoFollowOpener.open(path, create).also { opened += path.fileName.toString() }
        }
        ToolRegistry(workspaceTools(ws))["copy_path"]!!.execute(JsonObject(mapOf("from" to JsonPrimitive("folders/vault/box"), "to" to JsonPrimitive("box"))))
        assertEquals(listOf("notes.md"), opened)
        assertEquals("vault", File(ws.base, "box/notes.md").readText())
    }

    @Test
    fun `a folder copied within the workspace is read with the same checks, and a failed copy leaves nothing`() = runTest {
        race(src)
        assertNothingLeaked(run("copy_path", "from" to "src", "to" to "copy"))
        assertFalse(FileTrees.exists(File(ws.base, "copy")))
        assertFalse(run("copy_path", "from" to "src", "to" to "copy").isError)
        assertEquals("plain notes\n", File(ws.base, "copy/notes.md").readText())
    }

    private companion object {
        const val SECRET = "SQLite-private-chat-history"
        val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(24)
    }
}
