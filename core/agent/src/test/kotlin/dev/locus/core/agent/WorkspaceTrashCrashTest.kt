package dev.locus.core.agent

import dev.locus.core.agent.tools.RestoreIncompleteException
import dev.locus.core.agent.tools.TrashEntry
import dev.locus.core.agent.tools.TrashStore
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.model.FileTrees
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A delete interrupted at any point never loses the file: it is in the workspace or listed in the trash (#742). */
class WorkspaceTrashCrashTest {
    private val base: File = Files.createTempDirectory("trashcrash").toFile().canonicalFile
    private val trashDir = File(base, "trash")
    private val ws = Workspace(File(base, "workspace"), trashDir)

    @AfterTest
    fun cleanup() {
        FileTrees.delete(base)
    }

    private fun note(): File = File(ws.base, "notes/a.md").apply { parentFile.mkdirs(); writeText("precious") }

    @Test
    fun `a failed entry write leaves the file in place and no folder in the trash`() {
        val file = note()
        ws.metaWriter = { _, _ -> throw IOException("No space left on device") }
        assertFailsWith<IOException> { ws.trash(file, TrashEntry.Reason.DELETED) }
        assertEquals("precious", file.readText())
        assertTrue(trashDir.listFiles().orEmpty().isEmpty())
        assertTrue(ws.trashEntries().isEmpty())
    }

    @Test
    fun `a failed move after the entry is written leaves the file in place and no entry`() {
        val file = note()
        ws.mover = { _, to -> to.writeText("pre"); throw IOException("copy failed") }
        assertFailsWith<IOException> { ws.trash(file, TrashEntry.Reason.DELETED) }
        assertEquals("precious", file.readText())
        assertTrue(trashDir.listFiles().orEmpty().isEmpty())
        assertTrue(ws.trashEntries().isEmpty())
    }

    @Test
    fun `a kept copy whose entry cannot be written is removed`() {
        val file = note()
        ws.metaWriter = { _, _ -> throw IOException("No space left on device") }
        assertFailsWith<IOException> { ws.backup(file, TrashEntry.Reason.OVERWRITTEN) }
        assertFailsWith<IOException> { ws.keep("folders/x/a.md", "f1", TrashEntry.Reason.DELETED, false) { it.writeText("x") } }
        assertEquals("precious", file.readText())
        assertTrue(trashDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `two items that draw the same name in the trash each keep their own copy`() {
        val names = ArrayDeque(listOf("1-aa", "1-aa", "1-bb", "1-bb", "1-aa", "1-cc", "1-cc", "1-dd"))
        ws.newId = { names.removeFirst() }
        val first = ws.trash(note(), TrashEntry.Reason.DELETED)
        // In one place, the later item would replace the earlier copy, or fail to move.
        val folder = File(ws.base, "dir").apply { mkdirs() }.also { File(it, "b.md").writeText("folder") }
        val second = ws.trash(folder, TrashEntry.Reason.DELETED)
        val third = ws.backup(note().apply { writeText("newer") }, TrashEntry.Reason.OVERWRITTEN)
        val fourth = ws.keep("folders/x/a.md", "f1", TrashEntry.Reason.DELETED, false) { it.writeText("connected") }
        assertEquals(listOf("1-aa", "1-bb", "1-cc", "1-dd"), listOf(first, second, third, fourth).map { it.id })
        assertEquals("precious", ws.trashPayload(first.id)!!.readText())
        assertEquals("folder", File(ws.trashPayload(second.id)!!, "b.md").readText())
        assertEquals("newer", ws.trashPayload(third.id)!!.readText())
        assertEquals("connected", ws.trashPayload(fourth.id)!!.readText())
    }

    @Test
    fun `a delete interrupted before the entry was written is listed and restores`() {
        val dir = File(trashDir, "1700000000000-ab").apply { mkdirs() }
        File(dir, "payload").writeText("precious")
        assertRecoverable(dir.name, 1_700_000_000_000L)
    }

    @Test
    fun `a truncated entry file is listed and restores`() {
        val dir = File(trashDir, "1700000000001-cd").apply { mkdirs() }
        File(dir, "payload").writeText("precious")
        File(dir, "entry.json").writeText("""{"id":"1700000000001-cd","originalPath":"no""")
        assertRecoverable(dir.name, 1_700_000_000_001L)
    }

    @Test
    fun `a recovered folder restores with its files`() {
        val dir = File(trashDir, "1700000000002-ef").apply { mkdirs() }
        File(dir, "payload/sub").mkdirs()
        File(dir, "payload/sub/b.txt").writeText("deep")
        val entry = ws.trashEntries().single()
        assertTrue(entry.isDirectory)
        ws.restore(entry.id)
        assertEquals("deep", File(ws.base, "${entry.originalPath}/sub/b.txt").readText())
    }

    @Test
    fun `a crash after the entry is written but before the move leaves the file in place and nothing listed`() {
        val file = note()
        // The process dies inside the move: entry.json is on disk, the file was never moved.
        ws.mover = { _, _ -> throw Killed() }
        assertFailsWith<Killed> { ws.trash(file, TrashEntry.Reason.DELETED) }
        val dir = trashDir.listFiles().orEmpty().single()
        assertEquals(setOf("entry.json"), dir.list().orEmpty().toSet())
        assertEquals("precious", file.readText())
        assertTrue(ws.trashEntries().isEmpty())
    }

    @Test
    fun `a copy cut off by a crash is not taken for the payload`() {
        val dir = File(trashDir, "1700000000006-ac").apply { mkdirs() }
        File(dir, "payload.partial").writeText("prec")
        File(dir, "entry.json").writeText("""{"id":"1700000000006-ac","originalPath":"notes/a.md","reason":"DELETED","trashedAt":1,"isDirectory":false}""")
        assertTrue(ws.trashEntries().isEmpty())
    }

    @Test
    fun `undo refuses an entry whose details were lost instead of restoring it elsewhere`() {
        val dir = File(trashDir, "1700000000007-ad").apply { mkdirs() }
        File(dir, "payload").writeText("precious")
        assertFailsWith<ToolException> { ws.restore(dir.name, allowRecovered = false) }
        assertEquals("precious", File(dir, "payload").readText())
    }

    private class Killed : Error("process killed")

    @Test
    fun `folders with no payload and leftover temp files are skipped`() {
        File(trashDir, "1700000000003-aa").apply { mkdirs(); File(this, "entry.json.tmp").writeText("{") }
        File(trashDir, "1700000000004-bb").mkdirs()
        assertTrue(ws.trashEntries().isEmpty())
    }

    @Test
    fun `recovery never overwrites a file already at the recovered path`() {
        val dir = File(trashDir, "1700000000005-ab").apply { mkdirs() }
        File(dir, "payload").writeText("precious")
        val entry = ws.trashEntries().single()
        val taken = File(ws.base, entry.originalPath).apply { parentFile.mkdirs(); writeText("newer") }
        ws.restore(entry.id)
        assertEquals("precious", taken.readText())
        assertEquals("newer", File(trashDir, ws.trashEntries().single().id).resolve("payload").readText())
    }

    @Test
    fun `a normal trash restores and never leaves a temp entry file`() {
        val file = note()
        val entry = ws.trash(file, TrashEntry.Reason.DELETED)
        assertFalse(file.exists())
        val dir = File(trashDir, entry.id)
        assertEquals(setOf("entry.json", "payload"), dir.list().orEmpty().toSet())
        assertEquals(listOf(entry), ws.trashEntries())
        ws.restore(entry.id)
        assertEquals("precious", file.readText())
    }

    private fun assertRecoverable(id: String, trashedAt: Long) {
        val entry = ws.trashEntries().single()
        assertEquals(id, entry.id)
        assertEquals(trashedAt, entry.trashedAt)
        assertFalse(entry.isDirectory)
        val restoredTo = ws.restore(entry.id)
        assertEquals("precious", File(ws.base, restoredTo).readText())
        assertTrue(ws.trashEntries().isEmpty())
    }

    @Test
    fun `putting a copy back that fails leaves what was there, and nothing in the trash`() {
        val file = note()
        assertFailsWith<IOException> { ws.restoreCopy("notes/a.md", File(base, "no-such-copy"), 0b110_100_100) }
        assertEquals("precious", file.readText())
        assertTrue(ws.trashEntries().isEmpty())
    }

    @Test
    fun `when what was there can't come back either, it stays in the trash and the error says so`() {
        val file = note()
        val copy = File(base, "copy").apply { writeText("newer") }
        val folder = file.parentFile
        // Its folder can't be written in once the file has moved to the trash.
        ws.mover = { from, to -> TrashStore.move(from, to); folder.setWritable(false) }
        val e = try {
            assertFailsWith<Exception> { ws.restoreCopy("notes/a.md", copy, 0b110_100_100) }
        } finally {
            folder.setWritable(true)
        }
        assertTrue(e is RestoreIncompleteException && e.kept && "in the workspace trash" in e.message.orEmpty(), e.toString())
        assertFalse(file.exists())
        assertEquals("precious", ws.trashPayload(ws.trashEntries().single().id)!!.readText())
    }
}
