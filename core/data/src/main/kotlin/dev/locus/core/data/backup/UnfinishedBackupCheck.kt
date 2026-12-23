package dev.locus.core.data.backup

import dev.locus.core.datastore.AutoBackupStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Reads a noted automatic backup ([dev.locus.core.model.AutoBackupSettings.writing]) to its end, to tell a whole
 * file from one a killed process left unfinished (docs/design/backup.md, "Finished but not noted"). It streams
 * the file, as ManualBackup's check does: nothing is held in memory.
 *
 * [limitMillis] caps the whole check. It is looked at between chunks with [elapsed], a monotonic clock in
 * milliseconds, and the wait for the reading ends then too: a provider that blocks inside one read keeps its thread,
 * not the backups.
 */
class UnfinishedBackupCheck(
    private val limitMillis: Long = LIMIT_MILLIS,
    private val elapsed: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) {
    enum class Verdict {
        /** Read to its end and authenticated: a finished backup. */
        Whole,

        /**
         * Read to its end and not whole: empty, no header, cut off, failing authentication, or an archive that was
         * never finished (closing the encryption after a failed write authenticates what was written so far).
         */
        Broken,

        /** Can't tell: another password, a provider error, or the time ran out. Never deleted on doubt. */
        Unknown,
    }

    suspend fun check(folder: BackupFolder, name: String, password: CharArray): Verdict = withContext(Dispatchers.IO) {
        // Its own copy: the caller wipes [password], and a read that blocks may outlive the wait.
        val own = password.copyOf()
        val reading = reads.async {
            try {
                read(folder, name, own)
            } finally {
                own.fill('\u0000')
            }
        }
        try {
            withTimeoutOrNull(limitMillis) { reading.await() } ?: Verdict.Unknown
        } finally {
            reading.cancel()
        }
    }

    private val reads = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Suppress("TooGenericExceptionCaught") // Anything unexpected is "can't tell": the file is never deleted on doubt.
    private suspend fun read(folder: BackupFolder, name: String, password: CharArray): Verdict {
        val start = elapsed()
        var source: WatchedStream? = null
        return try {
            WatchedStream(folder.open(name)).also { source = it }.buffered(BUFFER).use { readThrough(it, password, start) }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("SwallowedException") e: BackupException) {
            // A header refused as missing or damaged is Broken; a password check mismatch or a newer format isn't.
            val broken = e.error == BackupError.NotABackup || e.error == BackupError.Damaged
            if (broken) brokenOrUnknown(folder, name, source) else Verdict.Unknown
        } catch (_: IOException) {
            // Tink's own IOException is a damaged or cut-off stream; the provider's (opening or reading) is doubt.
            brokenOrUnknown(folder, name, source)
        } catch (_: Exception) {
            Verdict.Unknown
        }
    }

    /** Broken only if the provider gave the whole file: no error, and not fewer bytes than it says the file has. */
    private fun brokenOrUnknown(folder: BackupFolder, name: String, source: WatchedStream?): Verdict {
        val gaveAll = source != null && !source.failed && runCatching {
            val size = folder.size(name)
            size == null || !source.ended || source.count >= size
        }.getOrDefault(false)
        return if (gaveAll) Verdict.Broken else Verdict.Unknown
    }

    private suspend fun readThrough(input: InputStream, password: CharArray, start: Long): Verdict {
        val opened = BackupCrypto.open(input)
        val plain = BackupCrypto.decrypt(opened, BackupCrypto.unlock(opened, password))
        val chunk = ByteArray(BUFFER)
        val context = currentCoroutineContext()
        val tail = ZipTail()
        while (true) {
            val n = plain.read(chunk)
            if (n < 0) break
            tail.add(chunk, n)
            context.ensureActive()
            if (elapsed() - start > limitMillis) return Verdict.Unknown
        }
        return if (tail.finished()) Verdict.Whole else Verdict.Broken
    }

    /** The last bytes of the archive: a finished zip without a comment ends in its 22-byte end record (`PK\5\6`). */
    private class ZipTail {
        private var last = ByteArray(0)

        fun add(chunk: ByteArray, n: Int) {
            last = (last + chunk.copyOfRange(maxOf(0, n - END_RECORD), n)).let { it.copyOfRange(maxOf(0, it.size - END_RECORD), it.size) }
        }

        fun finished(): Boolean = last.size == END_RECORD && last.copyOf(END_MAGIC.size).contentEquals(END_MAGIC)
    }

    /** The provider's stream, noting whether it failed, so its errors aren't taken for a damaged file. */
    private class WatchedStream(source: InputStream) : FilterInputStream(source) {
        @Volatile var failed = false
        var count = 0L
        var ended = false

        override fun read(): Int = watched { super.read() }.also { if (it < 0) ended = true else count++ }

        override fun read(b: ByteArray, off: Int, len: Int): Int =
            watched { super.read(b, off, len) }.also { if (it < 0) ended = true else count += it }

        override fun skip(n: Long): Long = watched { super.skip(n) }

        override fun available(): Int = watched { super.available() }

        override fun close() = watched { super.close() }

        private inline fun <T> watched(block: () -> T): T = try {
            block()
        } catch (e: IOException) {
            failed = true
            throw e
        }
    }

    companion object {
        /** Only after a kill mid-run; two minutes is many times what a backup of base data takes to read. */
        const val LIMIT_MILLIS = 120_000L
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val BUFFER = 256 * 1024
        private const val END_RECORD = 22
        private val END_MAGIC = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 5, 6)
    }
}

/**
 * What the next run does with a noted file ([dev.locus.core.model.AutoBackupSettings.writing]): only in the folder
 * it was written to, only by its exact name, only if it is one of ours. A whole one is kept and recorded, a broken
 * one deleted; one Locus can't tell about is left and not recorded. Either way the note is cleared, so a slow or
 * odd file never stops backups for good.
 */
internal class UnfinishedBackups(private val store: AutoBackupStore, private val check: UnfinishedBackupCheck) {
    suspend fun settle(folder: BackupFolder, uri: String, listed: List<String>, password: CharArray) {
        val s = store.current()
        val left = s.writing ?: return
        val verdict = when {
            // Another folder (a synced or copied backup of that name is a good one, #855), a note from a version
            // without the folder, a name that isn't ours, or a file already gone: nothing to check.
            s.writingIn != uri || !AUTO_BACKUP_NAME.matches(left) || left !in listed -> UnfinishedBackupCheck.Verdict.Unknown
            // An earlier check never ended (a provider that blocked, the job stopped): give up on it.
            s.checking == left -> UnfinishedBackupCheck.Verdict.Unknown
            else -> {
                // Noted before the file is opened: the provider may block inside one read until the job is stopped.
                store.update { it.copy(checking = left) }
                check.check(folder, left, password)
            }
        }
        if (verdict == UnfinishedBackupCheck.Verdict.Broken) {
            // A folder that won't delete it keeps the file: it must not stop every backup from here on.
            runCatching { folder.delete(left) }
        }
        store.update {
            val cleared = it.copy(writing = null, writingIn = null, checking = null)
            if (verdict == UnfinishedBackupCheck.Verdict.Whole) cleared.withRecorded(uri, listOf(left)) else cleared
        }
    }
}
