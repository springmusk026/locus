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

        /** What the document says it holds, when a test needs [Held.UNKNOWN] (a write-only provider). */
        var heldOverride: Held? = null

        /** Opening to write fails (a provider error), before anything is written. */
        var failOpen = false

        /** A write throws this part-way (anything, not only an IOException). */
        var writeFailure: Exception? = null
        var opens = 0

        override fun held(): Held = heldOverride ?: if (file.exists() && file.length() > 0) Held.BYTES else Held.EMPTY
        override fun openIn(): InputStream = if (failRead) throw IOException("read refused") else file.inputStream()
        override fun delete() {
            deleted = true
            file.delete()
        }

        override fun openOut(requireTruncate: Boolean): OutputStream {
            if (failOpen) throw IOException("can't open the document")
            opens++
            val out = file.outputStream()
            return object : OutputStream() {
                private var written = 0L
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    writeFailure?.let { throw it }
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
        assertTrue(doc.deleted)
    }

    /** Once writing has started, any failure (not only an IOException) is a failed save, never "nothing was written". */
    @Test
    fun `any failure while writing is a failed save, and the new file goes`() {
        val kept = keep(1_767_225_600_000, 1_000)
        copies.refresh()
        val doc = Doc(picked).apply { writeFailure = IllegalStateException("provider bug") }

        assertFailsWith<RecoveryCopyNotSavedException> { copies.save(copies.copies.value.single().name, doc) }
        assertTrue(kept.isFile)
        assertTrue(doc.deleted)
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

    @Test
    fun `a link out of the folder is refused`() {
        keep(1_767_225_600_000, 10)
        val outside = File(filesDir, "secret.db").apply { writeText("keep me") }
        val link = File(dir, "1767312000000.locusbackup")
        java.nio.file.Files.createSymbolicLink(link.toPath(), outside.toPath())
        val copy = RecoveryCopy(link.name, 7, 0)
        copies.refresh()
        assertEquals(listOf("1767225600000.locusbackup"), copies.copies.value.map { it.name })

        assertFalse(copies.delete(copy))
        assertFailsWith<RecoveryCopyMissingException> { copies.save(copy.name, Doc(picked)) }
        assertEquals("keep me", outside.readText())
        assertFalse(picked.exists() && picked.length() > 0)
    }

    /** Deleted meanwhile (another screen, a second tap): it is gone, which is what was asked. */
    @Test
    fun `deleting a copy that is already gone counts as deleted`() {
        val file = keep(1_767_225_600_000, 10)
        copies.refresh()
        val copy = copies.copies.value.single()
        file.delete()

        assertTrue(copies.delete(copy))
        assertEquals(emptyList(), copies.copies.value)
    }

    /** A file that holds something, or can't be read to tell, is never written over or deleted: it isn't opened. */
    @Test
    fun `a file that isn't new and empty is refused and left exactly as it was`() {
        val kept = keep(1_767_225_600_000, 1_000)
        copies.refresh()
        val before = ByteArray(5_000) { 7 }
        for (held in listOf(Held.BYTES, Held.UNKNOWN)) {
            picked.writeBytes(before)
            val doc = Doc(picked).apply { heldOverride = held }

            assertFailsWith<RecoveryCopyTargetNotEmptyException>(held.name) { copies.save(copies.copies.value.single().name, doc) }

            assertEquals(0, doc.opens, held.name)
            assertFalse(doc.deleted, held.name)
            assertContentEquals(before, picked.readBytes(), held.name)
        }
        assertTrue(kept.isFile)
    }

    /** A location that won't open the file: nothing was written, said as such, and the empty file goes. */
    @Test
    fun `a location that refuses to open the file is not a failed write`() {
        keep(1_767_225_600_000, 1_000)
        copies.refresh()
        val doc = Doc(picked).apply { failOpen = true }

        val e = assertFailsWith<IOException> { copies.save(copies.copies.value.single().name, doc) }

        assertFalse(e is RecoveryCopyNotSavedException)
        assertTrue(doc.deleted)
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
