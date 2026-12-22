package dev.locus.core.data.backup

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The earlier backups kept in `filesDir/backup-recovery` after a failed manual backup couldn't put them back
 * ([RecoveryCopies], #768): listed newest first, saved to a picked file and checked, and deleted only when asked.
 */
class RecoveryCopiesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val filesDir by lazy { tmp.newFolder("files") }
    private val dir by lazy { File(filesDir, "backup-recovery") }
    private val copies by lazy { RecoveryCopies(dir) }
    private val picked by lazy { File(tmp.newFolder("saf"), "locus-recovered.locusbackup") }

    private fun keep(millis: Long, size: Int): File =
        File(dir.apply { mkdirs() }, "$millis.locusbackup").apply { writeBytes(ByteArray(size) { (it % 251).toByte() }) }

    /** The picked document. [dropAfter] bytes in, it quietly stops storing them (a provider that loses the end). */
    private inner class Doc(private val file: File) : ManualBackupTarget {
        var dropAfter = Long.MAX_VALUE
        var failRead = false
        var deleted = false

        /** No "wt" mode: asking to replace what the file holds throws, as [SafBackupTarget] does. */
        var noTruncate = false

        override fun held(): Held = if (file.exists() && file.length() > 0) Held.BYTES else Held.EMPTY
        override fun openIn(): InputStream = if (failRead) throw IOException("read refused") else file.inputStream()
        override fun delete() {
            deleted = true
            file.delete()
        }

        override fun openOut(requireTruncate: Boolean): OutputStream {
            if (requireTruncate && noTruncate) throw IOException("This location can't replace a file's contents")
            val out = file.outputStream()
            return object : OutputStream() {
                private var written = 0L
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    val keep = (dropAfter - written).coerceIn(0, len.toLong()).toInt()
                    out.write(b, off, keep)
                    written += len
                }
                override fun close() = out.close()
            }
        }
    }

    @Test
    fun `no folder means no copies`() {
        copies.refresh()
        assertEquals(emptyList(), copies.copies.value)
    }

    @Test
    fun `copies are listed newest first with their size and when they were kept`() {
        keep(1_767_225_600_000, 10)
        keep(1_767_312_000_000, 20)
        // Not a kept copy: a folder, and a file of another kind.
        File(dir, "sub.locusbackup").mkdirs()
        File(dir, "notes.txt").writeText("x")
        copies.refresh()
        assertEquals(
            listOf(
                RecoveryCopy("1767312000000.locusbackup", 20, 1_767_312_000_000),
                RecoveryCopy("1767225600000.locusbackup", 10, 1_767_225_600_000),
            ),
            copies.copies.value,
        )
    }

    @Test
    fun `a name that isn't a time uses when the file was last changed`() {
        val file = File(dir.apply { mkdirs() }, "old.locusbackup").apply { writeText("abc") }
        file.setLastModified(1_700_000_000_000)
        copies.refresh()
        assertEquals(listOf(RecoveryCopy("old.locusbackup", 3, 1_700_000_000_000)), copies.copies.value)
    }

    @Test
    fun `a save copies every byte, checks it, and keeps the copy`() {
        val kept = keep(1_767_225_600_000, 300_000)
        copies.refresh()
        val copy = copies.copies.value.single()

        copies.save(copy.name, Doc(picked))

        assertContentEquals(kept.readBytes(), picked.readBytes())
        assertTrue(kept.isFile)
        assertEquals(listOf(copy), copies.copies.value)
    }

    @Test
    fun `a save whose file comes out shorter fails, and the copy is kept`() {
        val kept = keep(1_767_225_600_000, 300_000)
        copies.refresh()
        val doc = Doc(picked).apply { dropAfter = 1_000 }

        val e = assertFailsWith<RecoveryCopyNotSavedException> { copies.save(copies.copies.value.single().name, doc) }

        assertFalse(e.replaced)
        assertTrue(kept.isFile)
        assertEquals(300_000, kept.length())
        // The incomplete file the save dialog made is no use: it goes.
        assertTrue(doc.deleted)
        assertEquals(1, copies.copies.value.size)
    }

    @Test
    fun `a save that can't be read back to check counts as failed`() {
        val kept = keep(1_767_225_600_000, 1_000)
        copies.refresh()
        val doc = Doc(picked).apply { failRead = true }

        assertFailsWith<RecoveryCopyNotSavedException> { copies.save(copies.copies.value.single().name, doc) }
        assertTrue(kept.isFile)
    }

    @Test
    fun `delete removes the copy, and the folder once it is empty`() {
        keep(1_767_225_600_000, 10)
        keep(1_767_312_000_000, 20)
        copies.refresh()
        val (newer, older) = copies.copies.value

        assertTrue(copies.delete(older))
        assertEquals(listOf(newer), copies.copies.value)
        assertTrue(dir.isDirectory)

        assertTrue(copies.delete(newer))
        assertEquals(emptyList(), copies.copies.value)
        assertFalse(dir.exists())
    }

    @Test
    fun `only files directly inside the folder are touched`() {
        keep(1_767_225_600_000, 10)
        val outside = File(filesDir, "settings.locusbackup").apply { writeText("keep me") }
        File(dir, "nested").mkdirs()
        val nested = File(dir, "nested/1.locusbackup").apply { writeText("keep me") }

        for (name in listOf("../settings.locusbackup", "nested/1.locusbackup", "..", "", outside.absolutePath)) {
            val copy = RecoveryCopy(name, 7, 0)
            assertFalse(copies.delete(copy), name)
            assertFailsWith<RecoveryCopyMissingException>(name) { copies.save(copy.name, Doc(picked)) }
        }
        assertTrue(outside.isFile)
        assertTrue(nested.isFile)
        assertEquals(1, copies.copies.value.size)
    }

    /**
     * The user picked a file that already held something. It is written over, so a save that comes out short reports
     * that (the file no longer holds what it did), keeps the copy, and doesn't delete the user's file.
     */
    @Test
    fun `a short save over a file that held something says it was written over and keeps both`() {
        val kept = keep(1_767_225_600_000, 300_000)
        picked.writeBytes(ByteArray(500_000) { 7 })
        copies.refresh()
        val doc = Doc(picked).apply { dropAfter = 1_000 }

        val e = assertFailsWith<RecoveryCopyNotSavedException> { copies.save(copies.copies.value.single().name, doc) }

        assertTrue(e.replaced, e.message)
        assertFalse(doc.deleted)
        assertTrue(picked.isFile)
        assertEquals(300_000, kept.length())
    }

    /** Over a file that held more, the copy replaces it whole: no trailing old bytes, and the check passes. */
    @Test
    fun `a save over a longer file replaces it exactly`() {
        val kept = keep(1_767_225_600_000, 1_000)
        picked.writeBytes(ByteArray(5_000) { 7 })
        copies.refresh()

        copies.save(copies.copies.value.single().name, Doc(picked))

        assertContentEquals(kept.readBytes(), picked.readBytes())
    }

    /** A location that can't replace a file's contents: nothing is written and the user's file stays as it was. */
    @Test
    fun `a location that can't replace the file leaves it as it was`() {
        keep(1_767_225_600_000, 1_000)
        val before = ByteArray(5_000) { 7 }
        picked.writeBytes(before)
        copies.refresh()
        val doc = Doc(picked).apply { noTruncate = true }

        val e = assertFailsWith<IOException> { copies.save(copies.copies.value.single().name, doc) }

        assertFalse(e is RecoveryCopyNotSavedException)
        assertContentEquals(before, picked.readBytes())
        assertFalse(doc.deleted)
    }

    /** The copy is gone (a dialog that outlived Locus, or deleted meanwhile): the empty file the dialog made goes too. */
    @Test
    fun `saving a copy that isn't there removes the empty file the dialog made`() {
        picked.createNewFile()
        val doc = Doc(picked)

        assertFailsWith<RecoveryCopyMissingException> { copies.save("1767225600000.locusbackup", doc) }

        assertTrue(doc.deleted)
        assertFalse(picked.exists())
    }
}
