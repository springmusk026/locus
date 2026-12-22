package dev.locus.core.data.backup

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileNotFoundException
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

        override fun held(): Held = if (file.exists() && file.length() > 0) Held.BYTES else Held.EMPTY
        override fun openIn(): InputStream = if (failRead) throw IOException("read refused") else file.inputStream()
        override fun delete() {
            deleted = true
            file.delete()
        }

        override fun openOut(requireTruncate: Boolean): OutputStream {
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

        copies.save(copy, Doc(picked))

        assertContentEquals(kept.readBytes(), picked.readBytes())
        assertTrue(kept.isFile)
        assertEquals(listOf(copy), copies.copies.value)
    }

    @Test
    fun `a save whose file comes out shorter fails, and the copy is kept`() {
        val kept = keep(1_767_225_600_000, 300_000)
        copies.refresh()
        val doc = Doc(picked).apply { dropAfter = 1_000 }

        assertFailsWith<RecoveryCopyNotSavedException> { copies.save(copies.copies.value.single(), doc) }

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

        assertFailsWith<RecoveryCopyNotSavedException> { copies.save(copies.copies.value.single(), doc) }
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
            assertFailsWith<FileNotFoundException>(name) { copies.save(copy, Doc(picked)) }
        }
        assertTrue(outside.isFile)
        assertTrue(nested.isFile)
        assertEquals(1, copies.copies.value.size)
    }
}
