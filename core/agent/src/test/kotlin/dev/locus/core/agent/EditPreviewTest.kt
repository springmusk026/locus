package dev.locus.core.agent

import dev.locus.core.agent.tools.FileReads
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.agent.tools.workspaceTools
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The approval card's diff for write_file, edit_file and multi_edit (#455): worked out as the tool would
 * apply the change, from the file as it is now, for every state the card shows, without writing anything.
 */
class EditPreviewTest {
    private val base: File = Files.createTempDirectory("locus").toFile()
    private val ws = Workspace(File(base, "workspace"), File(base, "trash"))
    private val reads = FileReads()
    private val tools = ToolRegistry(workspaceTools(ws, reads = reads))

    @AfterTest
    fun cleanup() {
        base.deleteRecursively()
    }

    private fun json(v: Any): JsonElement = when (v) {
        is JsonElement -> v
        is Boolean -> JsonPrimitive(v)
        else -> JsonPrimitive(v.toString())
    }

    private fun obj(vararg args: Pair<String, Any>) = JsonObject(args.associate { (k, v) -> k to json(v) })

    /** The diff the card would show for [name]'s call, asked as the loop asks it (inside the chat's context). */
    private suspend fun preview(name: String, vararg args: Pair<String, Any>): FileDiff? =
        withContext(ToolCallContext(CHAT, "call", depth = 0, reviewer = null)) { tools[name]!!.preview(obj(*args)) }?.diff

    private fun write(path: String, text: String) = ws.resolve(path).apply { parentFile?.mkdirs(); writeText(text) }

    /** Marks [path] as read by the chat, as read_file does. */
    private fun markRead(path: String) = reads.record(CHAT, ws.resolve(path))

    /** Every file under the workspace and the trash, with its contents, to show the preview wrote nothing. */
    private fun tree(): Map<String, String> = base.walkTopDown().filter { it.isFile }.associate { it.relativeTo(base).path to it.readText() }

    @Test
    fun `an edit shows the unified diff it would make and writes nothing`() = runTest {
        write("app.py", "def f():\n    return 1\n\nprint(f())\n")
        markRead("app.py")
        val before = tree()
        val diff = assertNotNull(preview("edit_file", "path" to "app.py", "old_text" to "    return 1", "new_text" to "    return 2"))
        assertEquals(FileDiff.State.CHANGE, diff.state)
        assertEquals("app.py", diff.path)
        assertEquals(1, diff.added)
        assertEquals(1, diff.removed)
        assertEquals(listOf("@@ -1,4 +1,4 @@", " def f():", "-    return 1", "+    return 2", " ", " print(f())"), diff.lines)
        assertEquals(0, diff.moreChanged)
        // The preview only reads: no file changed, nothing went to the trash.
        assertEquals(before, tree())
    }

    @Test
    fun `a lenient match is previewed where the tool would apply it, and says so`() = runTest {
        write("a.py", "class A:\n    def f(self):\n        x = 1\n        return x\n")
        markRead("a.py")
        val diff = assertNotNull(preview("edit_file", "path" to "a.py", "old_text" to "x = 1\nreturn x", "new_text" to "x = 2\nreturn x"))
        assertEquals(FileDiff.State.CHANGE, diff.state)
        assertTrue(diff.loose)
        assertTrue("+        x = 2" in diff.lines, diff.lines.toString())
    }

    @Test
    fun `a file changed since the chat read it only matches exactly, as the edit would`() = runTest {
        write("a.py", "def f():  \n    return 1   \n")
        markRead("a.py")
        // Changed on disk after the read: the lenient tiers are off, so the whitespace-blind match fails.
        write("a.py", "def f():  \n    return 1   \n# more\n")
        val diff = assertNotNull(preview("edit_file", "path" to "a.py", "old_text" to "def f():\n    return 1\n", "new_text" to "def f():\n    return 2\n"))
        assertEquals(FileDiff.State.NO_MATCH, diff.state)
    }

    @Test
    fun `an edit that wouldn't match says so without a diff`() = runTest {
        write("a.txt", "alpha\nbeta\n")
        markRead("a.txt")
        val diff = assertNotNull(preview("edit_file", "path" to "a.txt", "old_text" to "gamma", "new_text" to "delta"))
        assertEquals(FileDiff.State.NO_MATCH, diff.state)
        assertTrue(diff.lines.isEmpty())
        assertNull(diff.failedEdit)
    }

    @Test
    fun `multi_edit applies its edits in order and names the one that wouldn't match`() = runTest {
        write("a.txt", "one\ntwo\nthree\n")
        markRead("a.txt")
        fun edit(old: String, new: String) = JsonObject(mapOf("old_text" to JsonPrimitive(old), "new_text" to JsonPrimitive(new)))
        val ok = assertNotNull(preview("multi_edit", "path" to "a.txt", "edits" to JsonArray(listOf(edit("one", "1"), edit("1\ntwo", "1\n2")))))
        assertEquals(FileDiff.State.CHANGE, ok.state)
        assertEquals(2, ok.added)
        assertEquals(2, ok.removed)
        val failed = assertNotNull(preview("multi_edit", "path" to "a.txt", "edits" to JsonArray(listOf(edit("one", "1"), edit("four", "4"), edit("three", "3")))))
        assertEquals(FileDiff.State.NO_MATCH, failed.state)
        assertEquals(2, failed.failedEdit)
        assertEquals(3, failed.edits)
    }

    @Test
    fun `a new file is all added`() = runTest {
        val diff = assertNotNull(preview("write_file", "path" to "src/new.kt", "content" to "fun main() {\n    println(1)\n}\n"))
        assertEquals(FileDiff.State.NEW_FILE, diff.state)
        assertEquals(3, diff.added)
        assertEquals(0, diff.removed)
        assertEquals(listOf("@@ -0,0 +1,3 @@", "+fun main() {", "+    println(1)", "+}"), diff.lines)
        // Nothing was created, not even the folder.
        assertTrue(!File(ws.base, "src").exists())
    }

    @Test
    fun `rewriting a file shows what changes, and an identical rewrite changes nothing`() = runTest {
        write("notes.md", "a\nb\nc\n")
        markRead("notes.md")
        val diff = assertNotNull(preview("write_file", "path" to "notes.md", "content" to "a\nB\nc\n"))
        assertEquals(FileDiff.State.CHANGE, diff.state)
        assertEquals(listOf("@@ -1,3 +1,3 @@", " a", "-b", "+B", " c"), diff.lines)
        assertEquals(FileDiff.State.NO_CHANGE, assertNotNull(preview("write_file", "path" to "notes.md", "content" to "a\nb\nc\n")).state)
    }

    @Test
    fun `a large diff is kept whole, and counts the changed lines the card has no room for`() = runTest {
        val content = (1..500).joinToString("\n", postfix = "\n") { "line $it" }
        val diff = assertNotNull(preview("write_file", "path" to "big.txt", "content" to content))
        assertEquals(FileDiff.State.NEW_FILE, diff.state)
        assertEquals(500, diff.added)
        assertEquals(501, diff.lines.size)
        assertEquals("+line 500", diff.lines.last())
        // The hunk header takes one of the lines, so 199 added lines stand on the card.
        assertEquals(500 - (FileDiff.MAX_LINES - 1), diff.moreChanged)
    }

    @Test
    fun `binary files and ones that can't be read have no diff`() = runTest {
        ws.resolve("logo.png").apply { writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0, 0, 0x0D)) }
        markRead("logo.png")
        assertEquals(FileDiff.State.BINARY, assertNotNull(preview("edit_file", "path" to "logo.png", "old_text" to "P", "new_text" to "Q")).state)
        assertEquals(FileDiff.State.BINARY, assertNotNull(preview("write_file", "path" to "logo.png", "content" to "text now")).state)
        // What would be written is binary.
        assertEquals(FileDiff.State.BINARY, assertNotNull(preview("write_file", "path" to "x.bin", "content" to "a\u0000b")).state)
        // A missing file can't be edited, and a path outside the workspace can't be read.
        assertEquals(FileDiff.State.UNREADABLE, assertNotNull(preview("edit_file", "path" to "missing.txt", "old_text" to "a", "new_text" to "b")).state)
        assertEquals(FileDiff.State.UNREADABLE, assertNotNull(preview("write_file", "path" to "../outside.txt", "content" to "x")).state)
        File(ws.base, "folder").mkdirs()
        assertEquals(FileDiff.State.UNREADABLE, assertNotNull(preview("write_file", "path" to "folder", "content" to "x")).state)
    }

    @Test
    fun `hidden characters are left out of the shown lines and counted`() = runTest {
        // A right-to-left override would make the card read differently from the file.
        val diff = assertNotNull(preview("write_file", "path" to "a.js", "content" to "let ok = \"\u202Eyes\";\n"))
        assertEquals(1, diff.hiddenChars)
        assertEquals(listOf("@@ -0,0 +1 @@", "+let ok = \"yes\";"), diff.lines)
    }

    @Test
    fun `arguments too broken to apply have no preview`() = runTest {
        write("a.txt", "a\n")
        markRead("a.txt")
        assertNull(preview("multi_edit", "path" to "a.txt", "edits" to JsonArray(emptyList())))
        assertNull(preview("write_file", "path" to "a.txt"))
    }

    private companion object {
        const val CHAT = "chat"
    }
}
