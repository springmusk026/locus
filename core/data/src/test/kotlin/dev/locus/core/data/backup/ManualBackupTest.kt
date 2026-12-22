package dev.locus.core.data.backup

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A manual backup into a file the user picked ([ManualBackup], what [BackupManager.backup] with a Uri uses): the file is
 * not touched until the whole backup is complete and checked in the cache, and a failure or cancel leaves it as it was.
 */
class ManualBackupTest {
    @get:Rule val tmp = TemporaryFolder()

    private val password = "correct horse battery staple".toCharArray()
    private val cache by lazy { tmp.newFolder("cache") }
    private val scratch by lazy { File(cache, "backup-1-manual") }
    private val picked by lazy { File(tmp.newFolder("saf"), "my.locusbackup") }
    private val oldBackup = ByteArray(300_000) { (it % 251).toByte() }

    /** Stands for the SAF document: [failWriteAfter] bytes into its first write it fails as a full disk (the space the old bytes held is there again for the put-back); [onWrite] runs on each write. */
    private inner class Doc(private val file: File) : ManualBackupTarget {
        var failWriteAfter = Long.MAX_VALUE
        var failRead = false
        var onWrite: () -> Unit = {}
        var opens = 0
        var deleted = false
        private var written = 0L

        /** What the target says it holds, when a test needs it to be [Held.UNKNOWN]. */
        var heldOverride: Held? = null

        /** The first write doesn't drop the old bytes, as a provider that ignores "wt" (trailing old bytes stay). */
        var ignoreTruncate = false

        /** Opening to write fails (a provider error). */
        var failOpen = false

        /** No "wt" mode: asking for one throws. */
        var noTruncate = false

        /** Opening to write again after the first time fails: the earlier backup can't be put back. */
        var failPutBack = false

        /** Runs on each read of the old bytes, before anything was written. */
        var onRead: () -> Unit = {}

        override fun held(): Held = heldOverride ?: if (file.exists() && file.length() > 0) Held.BYTES else Held.EMPTY
        override fun openIn(): InputStream {
            if (failRead) throw IOException("read failed")
            val input = file.inputStream()
            if (opens > 0) return input
            return object : InputStream() {
                override fun read(): Int = input.read().also { onRead() }
                override fun read(b: ByteArray, off: Int, len: Int): Int = input.read(b, off, len).also { onRead() }
                override fun close() = input.close()
            }
        }
        override fun delete() {
            deleted = true
            file.delete()
        }

        override fun openOut(requireTruncate: Boolean): OutputStream {
            val refused = when {
                requireTruncate && noTruncate -> "no truncating mode"
                failOpen -> "can't open the document"
                failPutBack && opens >= 1 -> "can't open again"
                else -> null
            }
            if (refused != null) throw IOException(refused)
            opens++
            written = 0
            val out: OutputStream = if (ignoreTruncate && opens == 1) OverwriteOut(file) else file.outputStream()
            return object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    onWrite()
                    val room = if (opens == 1) failWriteAfter - written else Long.MAX_VALUE
                    if (len > room) {
                        out.write(b, off, room.toInt().coerceAtLeast(0))
                        throw IOException("write failed: ENOSPC (No space left on device)")
                    }
                    out.write(b, off, len)
                    written += len
                }

                override fun flush() = out.flush()
                override fun close() = out.close()
            }
        }
    }

    /** Writes from the start without dropping what is there: a provider that ignores truncation. */
    private class OverwriteOut(file: File) : OutputStream() {
        private val raf = java.io.RandomAccessFile(file, "rw")
        override fun write(b: Int) = raf.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = raf.write(b, off, len)
        override fun close() = raf.close()
    }

    private fun doc(oldBytes: ByteArray?) = Doc(picked).also {
        picked.parentFile.mkdirs()
        // The save dialog makes an empty file; an existing one holds an earlier backup.
        picked.writeBytes(oldBytes ?: ByteArray(0))
    }

    private fun manual(doc: Doc) = ManualBackup(scratch, doc, password)

    /** A real encrypted backup: the database file is a header-only fake with room to give the file a few segments. */
    private fun backupBytes(): ByteArray {
        val db = File(tmp.newFolder(), "locus.db")
        // Random, so it doesn't compress: the backup is a few segments long.
        val bytes = kotlin.random.Random(7).nextBytes(2 * 1024 * 1024)
        "SQLite format 3\u0000".encodeToByteArray().copyInto(bytes)
        byteArrayOf(0, 0, 0, 8).copyInto(bytes, 60)
        db.writeBytes(bytes)
        val plan = BackupArchive.plan(BackupSources(databaseSnapshot = db, settingsFile = null, agentHome = tmp.newFolder(), workspace = null, vault = null))
        val manifest = BackupManifest(appVersion = "0.1.0", appVersionCode = 1, schemaVersion = 8, createdAt = 1, sections = plan.sections, contentVersion = 1)
        return ByteArrayOutputStream().also { out ->
            BackupCrypto.encrypt(out, password, iterations = 10_000).use { BackupArchive.write(it, plan, manifest) }
        }.toByteArray()
    }

    private val full by lazy { backupBytes() }
    private val manifest = BackupManifest(appVersion = "0.1.0", appVersionCode = 1, schemaVersion = 8, createdAt = 1, sections = emptyList())

    /** Writes [bytes] to the stream the way a backup does, then returns. */
    private fun writes(bytes: ByteArray): suspend ((() -> OutputStream)) -> BackupManifest = { open ->
        open().use { it.write(bytes) }
        manifest
    }

    /** True when [bytes] is a backup that opens with the password, authenticates to its end, and restores. */
    private fun assertValidBackup(bytes: ByteArray) {
        val opened = BackupCrypto.open(ByteArrayInputStream(bytes))
        val key = BackupCrypto.unlock(opened, password)
        val extracted = BackupArchive.extract(BackupCrypto.decrypt(opened, key), tmp.newFolder(), 8, NO_DATABASE_CHECK)
        assertEquals(8, extracted.manifest.schemaVersion)
    }

    private fun assertNoScratch() = assertEquals(emptyList(), cache.listFiles().orEmpty().map { it.name })

    @Test
    fun `a full disk while the backup is written leaves the earlier backup exactly as it was`() = runBlocking {
        val doc = doc(oldBackup)
        val e = assertFailsWith<BackupTempSpaceException> {
            manual(doc).write { open ->
                open().use { it.write(full, 0, 100_000) }
                throw IOException("write failed: ENOSPC (No space left on device)")
            }
        }
        assertTrue(e.cause?.message.orEmpty().contains("No space left"))
        assertEquals(0, doc.opens, "the picked file is never opened")
        assertContentEquals(oldBackup, picked.readBytes())
        assertNoScratch()
    }

    @Test
    fun `a full disk part-way through the copy into the picked file puts the earlier backup back`() = runBlocking {
        val doc = doc(oldBackup).apply { failWriteAfter = 100_000 }
        val e = assertFailsWith<IOException> { manual(doc).write(writes(full)) }
        assertTrue(e.message.orEmpty().contains("No space left"))
        assertTrue(doc.opens >= 2, "opened to write, then to put the old bytes back")
        assertContentEquals(oldBackup, picked.readBytes())
        assertNoScratch()
    }

    @Test
    fun `a cancel while the backup is written leaves the earlier backup exactly as it was`() = runBlocking {
        val doc = doc(oldBackup)
        val writing = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.IO) {
            manual(doc).write { open ->
                open().use { it.write(full, 0, 100_000) }
                writing.complete(Unit)
                awaitCancellation()
            }
        }
        writing.await()
        job.cancelAndJoin()
        assertEquals(0, doc.opens)
        assertContentEquals(oldBackup, picked.readBytes())
        assertNoScratch()
    }

    @Test
    fun `a cancel during the copy into the picked file doesn't cut it`() = runBlocking {
        val doc = doc(oldBackup)
        lateinit var job: kotlinx.coroutines.Job
        doc.onWrite = { job.cancel() }
        job = launch(Dispatchers.IO) { manual(doc).write(writes(full)) }
        job.join()
        assertTrue(job.isCancelled)
        assertContentEquals(full, picked.readBytes())
        assertValidBackup(picked.readBytes())
        assertNoScratch()
    }

    @Test
    fun `the new empty file the save dialog made is deleted when the backup fails or is cancelled`() = runBlocking {
        // The write fails.
        var doc = doc(null)
        assertFailsWith<BackupTempSpaceException> {
            manual(doc).write { throw IOException("No space left on device") }
        }
        assertTrue(doc.deleted)
        assertFalse(picked.exists())

        // The copy fails part-way: nothing cut-off stays.
        doc = doc(null).apply { failWriteAfter = 100_000 }
        assertFailsWith<IOException> { manual(doc).write(writes(full)) }
        assertTrue(doc.deleted)
        assertFalse(picked.exists())

        // Cancelled before the copy.
        doc = doc(null)
        val writing = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.IO) {
            manual(doc).write { open ->
                open().use { it.write(full, 0, 1000) }
                writing.complete(Unit)
                awaitCancellation()
            }
        }
        writing.await()
        job.cancelAndJoin()
        assertTrue(doc.deleted)
        assertFalse(picked.exists())
        assertNoScratch()
    }

    @Test
    fun `a backup that is cut short is caught before the picked file is touched`() = runBlocking {
        val doc = doc(oldBackup)
        // The stream closed without an error, but only half of it was written.
        assertFailsWith<BackupException> { manual(doc).write(writes(full.copyOf(full.size / 2))) }
        assertEquals(0, doc.opens)
        assertContentEquals(oldBackup, picked.readBytes())
        assertNoScratch()
    }

    @Test
    fun `a flipped byte in the temporary file is caught before the picked file is touched`() = runBlocking {
        val doc = doc(oldBackup)
        val damaged = full.copyOf().also { it[it.size - 100] = (it[it.size - 100] + 1).toByte() }
        assertFailsWith<BackupException> { manual(doc).write(writes(damaged)) }
        assertEquals(0, doc.opens)
        assertContentEquals(oldBackup, picked.readBytes())
    }

    @Test
    fun `when the earlier backup can't be copied aside the picked file isn't touched`() = runBlocking {
        val doc = doc(oldBackup).apply { failRead = true }
        assertFailsWith<IOException> { manual(doc).write(writes(full)) }
        assertEquals(0, doc.opens)
        assertFalse(doc.deleted, "a file that held a backup is never deleted")
        assertContentEquals(oldBackup, picked.readBytes())
        assertNoScratch()
    }

    @Test
    fun `a crash before the copy leaves the picked file alone`() = runBlocking {
        val doc = doc(oldBackup)
        class Crash : Error()
        assertFailsWith<Crash> { manual(doc).write { open -> open().use { it.write(full, 0, 1000) }; throw Crash() } }
        assertEquals(0, doc.opens)
        assertContentEquals(oldBackup, picked.readBytes())
    }

    @Test
    fun `a good backup replaces the earlier one, restores, and leaves nothing in the cache`() = runBlocking {
        val doc = doc(oldBackup)
        // The temporary file is under the cache, where the sweep for a dead process finds it.
        val seen = async { manual(doc).write { open -> assertTrue(scratch.parentFile == cache); writes(full)(open) } }
        assertEquals(manifest, seen.await())
        assertContentEquals(full, picked.readBytes())
        assertValidBackup(picked.readBytes())
        assertNoScratch()

        // And into the new empty file the save dialog makes.
        val fresh = doc(null)
        manual(fresh).write(writes(full))
        assertFalse(fresh.deleted)
        assertValidBackup(picked.readBytes())
        assertNoScratch()
    }

    @Test
    fun `a file reported as empty that holds bytes is not taken for new`() {
        assertEquals(Held.BYTES, classifyHeld(0L) { false })
        assertEquals(Held.BYTES, classifyHeld(null) { false })
        assertEquals(Held.EMPTY, classifyHeld(0L) { true })
        assertEquals(Held.EMPTY, classifyHeld(null) { true })
        assertEquals(Held.BYTES, classifyHeld(5L) { error("not read") })
        assertEquals(Held.UNKNOWN, classifyHeld(0L) { throw IOException("write-only") })
    }

    @Test
    fun `a file that can't be read is never deleted, and is still written`() = runBlocking {
        var doc = doc(oldBackup).apply { heldOverride = Held.UNKNOWN }
        assertFailsWith<BackupTempSpaceException> { manual(doc).write { throw IOException("No space left on device") } }
        assertFalse(doc.deleted)
        assertContentEquals(oldBackup, picked.readBytes())

        doc = doc(oldBackup).apply { heldOverride = Held.UNKNOWN; failWriteAfter = 100_000 }
        assertFailsWith<IOException> { manual(doc).write(writes(full)) }
        assertFalse(doc.deleted)

        doc = doc(oldBackup).apply { heldOverride = Held.UNKNOWN }
        manual(doc).write(writes(full))
        assertValidBackup(picked.readBytes())
    }

    @Test
    fun `a provider that keeps the old bytes after a write is caught and the earlier backup put back`() = runBlocking {
        // The earlier backup is longer than the new one: ignoring truncation would leave its tail behind.
        val longer = ByteArray(full.size + 50_000) { (it % 199).toByte() }
        val doc = doc(longer).apply { ignoreTruncate = true }
        val e = assertFailsWith<IOException> { manual(doc).write(writes(full)) }
        assertTrue(e.message.orEmpty().contains("bytes after the copy"), e.message)
        assertContentEquals(longer, picked.readBytes())
        assertNoScratch()
    }

    @Test
    fun `a location with no truncating mode is refused before anything is written`() = runBlocking {
        val doc = doc(oldBackup).apply { noTruncate = true }
        assertFailsWith<IOException> { manual(doc).write(writes(full)) }
        assertEquals(0, doc.opens)
        assertFalse(doc.deleted)
        assertContentEquals(oldBackup, picked.readBytes())
        assertFalse(File(cache, "backup-recovery").exists(), "nothing was lost, so nothing is kept")
    }

    @Test
    fun `a new empty file is deleted when it can't be opened for writing`() = runBlocking {
        val doc = doc(null).apply { failOpen = true }
        assertFailsWith<IOException> { manual(doc).write(writes(full)) }
        assertTrue(doc.deleted)
        assertNoScratch()
    }

    @Test
    fun `an unreadable location that may hold a backup is never written without truncation`() = runBlocking {
        val doc = doc(oldBackup).apply { heldOverride = Held.UNKNOWN; noTruncate = true }
        assertFailsWith<IOException> { manual(doc).write(writes(full)) }
        assertEquals(0, doc.opens)
        assertFalse(doc.deleted)
        assertContentEquals(oldBackup, picked.readBytes())
    }

    @Test
    fun `when the earlier backup can't be put back a copy of it is kept outside the scratch folder`() = runBlocking {
        val doc = doc(oldBackup).apply { failWriteAfter = 100_000; failPutBack = true }
        val e = assertFailsWith<BackupNotRestoredException> { manual(doc).write(writes(full)) }
        val kept = assertNotNull(e.kept)
        assertContentEquals(oldBackup, kept.readBytes())
        assertEquals(File(cache, "backup-recovery"), kept.parentFile)
        assertFalse(scratch.exists())
    }

    /**
     * The kept copy can't be moved (another file system) and the copy that stands in for the move fails part-way: no
     * cut-off `<millis>.locusbackup` is left for Settings to list as a good copy, and no part file either.
     */
    @Test
    fun `a kept copy cut short is never left where it would be listed`() = runBlocking {
        val doc = doc(oldBackup).apply { failWriteAfter = 100_000; failPutBack = true }
        val manual = ManualBackup(
            scratch, doc, password,
            move = { from, to -> from.name != "previous" && from.renameTo(to) },
            copy = { from, to ->
                to.outputStream().use { it.write(from.readBytes(), 0, 1_000) }
                throw IOException("write failed: ENOSPC (No space left on device)")
            },
        )
        val e = assertFailsWith<BackupNotRestoredException> { manual.write(writes(full)) }
        assertEquals(null, e.kept)
        val recovery = File(cache, "backup-recovery")
        assertEquals(emptyList(), recovery.listFiles().orEmpty().map { it.name })
        RecoveryCopies(recovery).apply { refresh() }.copies.value.let { assertEquals(emptyList(), it) }
    }

    /** The move fails but a whole copy succeeds: it is renamed into place under the name Settings lists. */
    @Test
    fun `a kept copy that had to be copied is renamed into place once complete`() = runBlocking {
        val doc = doc(oldBackup).apply { failWriteAfter = 100_000; failPutBack = true }
        val manual = ManualBackup(scratch, doc, password, move = { from, to -> from.name != "previous" && from.renameTo(to) })
        val e = assertFailsWith<BackupNotRestoredException> { manual.write(writes(full)) }
        val kept = assertNotNull(e.kept)
        assertContentEquals(oldBackup, kept.readBytes())
        assertTrue(kept.name.endsWith(".locusbackup"))
        assertEquals(listOf(kept.name), kept.parentFile.listFiles().orEmpty().map { it.name })
    }

    @Test
    fun `a cancel while the earlier backup is copied aside leaves the picked file alone`() = runBlocking {
        val doc = doc(oldBackup)
        lateinit var job: kotlinx.coroutines.Job
        doc.onRead = { job.cancel() }
        job = launch(Dispatchers.IO) { manual(doc).write(writes(full)) }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(0, doc.opens)
        assertContentEquals(oldBackup, picked.readBytes())
        assertNoScratch()
    }
}
