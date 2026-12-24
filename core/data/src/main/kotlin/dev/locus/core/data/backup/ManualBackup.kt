package dev.locus.core.data.backup

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.GeneralSecurityException

/** What the file the user picked holds, decided by reading it (a provider's reported size can be 0 for a file with content). */
internal enum class Held {
    /** Nothing: the new file the save dialog made. It is deleted when the backup fails. */
    EMPTY,

    /** Bytes (an earlier backup). Never deleted; kept aside before it is overwritten. */
    BYTES,

    /** Couldn't be read (a write-only provider): maybe an earlier backup, so never deleted and not kept aside. */
    UNKNOWN,
}

/** [reported] is the provider's size or null; [readsEmpty] reads the file and says whether it has no byte (throws when it can't be read). */
internal fun classifyHeld(reported: Long?, readsEmpty: () -> Boolean): Held = when {
    reported != null && reported > 0 -> Held.BYTES
    else -> try {
        if (readsEmpty()) Held.EMPTY else Held.BYTES
    } catch (_: IOException) {
        Held.UNKNOWN
    } catch (_: SecurityException) {
        Held.UNKNOWN
    }
}

/** The file the user picked in the save dialog for a manual backup, as [ManualBackup] uses it. Tests replace it. */
internal interface ManualBackupTarget {
    /** What it holds now ([classifyHeld]). */
    fun held(): Held

    /** Its current bytes. */
    fun openIn(): java.io.InputStream

    /**
     * Opens it for writing from the start. With [requireTruncate] the file's old bytes must be dropped on open ("wt"):
     * throws when the provider can't, rather than open it in a mode that leaves trailing old bytes.
     */
    fun openOut(requireTruncate: Boolean): OutputStream

    /** Deletes the file itself. */
    fun delete()
}

/** There wasn't room on the phone for the backup's temporary copy (or for a copy of the file it would replace). */
class BackupTempSpaceException(cause: Throwable) : IOException("Not enough free space for the temporary copy of the backup", cause)

/**
 * The earlier backup couldn't be put back into the picked file after the copy failed. A copy of it is kept at [kept]
 * (inside Locus, not swept), or null when even that failed.
 */
class BackupNotRestoredException(cause: Throwable, val kept: File?) : IOException("The earlier backup couldn't be put back", cause)

/**
 * A manual backup into the file the user picked (docs/design/backup.md, "Saving a backup"). The picked file is
 * never touched until the whole backup exists, complete and checked, in a scratch folder in the cache; only then is it
 * copied in, with cancelling ignored for that copy so it can't be cut short. If that copy fails, the file is put back as
 * it was (from a copy of its bytes kept first), or deleted when it was the new empty file the save dialog made.
 */
internal class ManualBackup(
    /** This backup's own folder in the cache, named so [BackupManager]'s sweep removes it if the process dies first. */
    private val scratch: File,
    private val target: ManualBackupTarget,
    private val password: CharArray,
    /** Where a kept copy of the earlier backup is moved if it can't be put back. Never swept. */
    private val recovery: File = File(scratch.parentFile, "backup-recovery"),
    /** Moves a file; false when it can't (another file system). Tests replace it to reach the copy below. */
    private val move: (from: File, to: File) -> Boolean = { from, to -> from.renameTo(to) },
    /** Copies a file whole, when [move] can't. Tests replace it with one that fails part-way. */
    private val copy: (from: File, to: File) -> Unit = { from, to -> from.copyTo(to, overwrite = true) },
) {
    /** Writes the backup through [produce], which gets a way to open the stream to write it to. Returns what it returns. */
    @Suppress("TooGenericExceptionCaught") // Whatever stops the backup, the picked file is put right before it goes on.
    suspend fun write(produce: suspend (open: () -> OutputStream) -> BackupManifest): BackupManifest {
        val held = target.held()
        var opened = false
        try {
            scratch.mkdirs()
            val file = File(scratch, "backup")
            val manifest = try {
                produce { file.outputStream() }
            } catch (e: IOException) {
                throw if (e.isNoSpace()) BackupTempSpaceException(e) else e
            }
            checkComplete(file)
            val previous = if (held == Held.BYTES) keepPrevious() else null
            // A cancel up to here leaves the picked file as it was; from here the copy runs to its end.
            currentCoroutineContext().ensureActive()
            opened = true
            copyIn(file, previous, held)
            return manifest
        } catch (e: Throwable) {
            // Before the copy nothing of the target was touched; the empty file the save dialog made is no use now.
            if (!opened && held == Held.EMPTY) withContext(NonCancellable) { runCatching { target.delete() } }
            throw e
        } finally {
            // The marker first: what is left of a folder half deleted isn't an earlier backup to keep.
            withContext(NonCancellable) { if (!marker(scratch).exists() || marker(scratch).delete()) scratch.deleteRecursively() }
        }
    }

    /**
     * Reads [file] back and authenticates every segment of it (the whole file is checked: a cut-off or damaged
     * one fails). It reads and decrypts but doesn't unpack, so it costs a fraction of writing it.
     */
    private suspend fun checkComplete(file: File) {
        try {
            file.inputStream().buffered(BUFFER).use { input ->
                val opened = BackupCrypto.open(input)
                val plain = BackupCrypto.decrypt(opened, BackupCrypto.unlock(opened, password))
                val chunk = ByteArray(BUFFER)
                val context = currentCoroutineContext()
                while (plain.read(chunk) >= 0) context.ensureActive()
            }
        } catch (e: IOException) {
            // A BackupException is one too: the header was refused.
            throw e as? BackupException ?: BackupException(BackupError.Damaged, e)
        } catch (e: GeneralSecurityException) {
            throw BackupException(BackupError.Damaged, e)
        }
    }

    /**
     * A copy of what the target holds, in the scratch folder, before it is overwritten, made in chunks so a cancel
     * stops it. Fails (the target untouched) without room. Its own length is what the copy read.
     */
    private suspend fun keepPrevious(): File {
        val copy = File(scratch, PREVIOUS)
        try {
            target.openIn().use { input -> copy.outputStream().use { out -> copyUnlessCancelled(input, out) } }
        } catch (e: IOException) {
            copy.delete()
            throw if (e.isNoSpace()) BackupTempSpaceException(e) else e
        } catch (e: kotlinx.coroutines.CancellationException) {
            copy.delete()
            throw e
        }
        return copy
    }

    @Suppress("TooGenericExceptionCaught") // Put back whatever stopped the copy, an Error included, then rethrow it.
    private suspend fun copyIn(file: File, previous: File?, held: Held) {
        withContext(NonCancellable) {
            // From here until the target is whole again, a process that dies leaves it cut off: the next start keeps the copy.
            previous?.let { marker(scratch).writeText("") }
            // Refused to open (a provider with no truncating mode): nothing was written, so nothing to put back, but
            // an empty file the save dialog made goes.
            val out = try {
                target.openOut(requireTruncate = held != Held.EMPTY)
            } catch (e: Throwable) {
                if (held == Held.EMPTY) runCatching { target.delete() }
                throw e
            }
            try {
                fill(file, out, held)
            } catch (e: Throwable) {
                throw putBack(previous, held, e) ?: e
            }
        }
    }

    /**
     * Copies [from] into the target and reads the target back to check it is exactly as long (a provider that ignores
     * truncation leaves trailing old bytes, which would make the backup unreadable). A file that can't be read
     * back ([Held.UNKNOWN]) can't be checked.
     */
    private fun put(from: File, held: Held) = fill(from, target.openOut(requireTruncate = held != Held.EMPTY), held)

    private fun fill(from: File, out: OutputStream, held: Held) {
        out.use { from.inputStream().use { input -> input.copyTo(it, BUFFER) } }
        if (held == Held.UNKNOWN) return
        val written = target.openIn().use { input ->
            val chunk = ByteArray(BUFFER)
            var total = 0L
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                total += n
            }
            total
        }
        if (written != from.length()) throw IOException("The file holds $written bytes after the copy, not ${from.length()}")
    }

    /**
     * Undoes a failed copy. Returns null when it did (or there was nothing to undo and the target wasn't deleted);
     * otherwise what to throw: when the earlier backup couldn't be put back, the copy kept aside moves out of the
     * scratch folder to [recovery].
     */
    @Suppress("TooGenericExceptionCaught") // Nothing here may hide the failure being reported.
    private fun putBack(previous: File?, held: Held, cause: Throwable): Throwable? = try {
        when {
            previous != null -> put(previous, Held.BYTES)
            held == Held.EMPTY -> target.delete()
        }
        null
    } catch (e: Exception) {
        cause.addSuppressed(e)
        previous?.let { BackupNotRestoredException(cause, keep(it)) }
    }

    /**
     * Moves the kept copy of the earlier backup somewhere that isn't swept; null if that failed too. When it can't be
     * moved it is copied to a `.part` file first, which the recovery section doesn't list, and renamed into place only
     * once complete: a copy cut short never shows as a kept backup.
     */
    private fun keep(previous: File): File? = keep(previous, recovery, move, copy)

    companion object {
        private const val BUFFER = 256 * 1024

        /** The copy of what the picked file held, in the scratch folder. */
        private const val PREVIOUS = "previous"

        /** In the scratch folder while the picked file is being written over: [PREVIOUS] is the only whole copy then. */
        private fun marker(scratch: File) = File(scratch, "copying")

        /**
         * At a start, before [scratch] of a process that died is deleted: when it died while the picked file was being
         * written over, the earlier backup moves to [recovery], where Settings offers it. False when it is still only in
         * [scratch], which must stay then.
         */
        fun rescue(scratch: File, recovery: File): Boolean {
            val previous = File(scratch, PREVIOUS)
            if (!marker(scratch).exists() || !previous.isFile) return true
            return keep(previous, recovery, { from, to -> from.renameTo(to) }, { from, to -> from.copyTo(to, overwrite = true) }) != null
        }

        @Suppress("TooGenericExceptionCaught")
        private fun keep(previous: File, recovery: File, move: (File, File) -> Boolean, copy: (File, File) -> Unit): File? {
            recovery.mkdirs()
            val dest = File(recovery, "${System.currentTimeMillis()}.locusbackup")
            if (runCatching { move(previous, dest) }.getOrDefault(false)) return dest
            val part = File(recovery, "${dest.name}.part")
            return try {
                copy(previous, part)
                if (!move(part, dest)) throw IOException("Couldn't move the kept copy into place")
                dest
            } catch (_: Exception) {
                part.delete()
                null
            }
        }
    }
}

/** Whether the disk was full, as Android's file calls say it. */
internal fun Throwable.isNoSpace(): Boolean =
    generateSequence(this) { it.cause }.mapNotNull { it.message }.any { "No space left" in it || "ENOSPC" in it }

/** Copies [input] to [out] in chunks, stopping with the coroutine's cancellation between them. */
private suspend fun copyUnlessCancelled(input: java.io.InputStream, out: OutputStream) {
    val context = currentCoroutineContext()
    val chunk = ByteArray(256 * 1024)
    while (true) {
        val n = input.read(chunk)
        if (n < 0) break
        out.write(chunk, 0, n)
        context.ensureActive()
    }
}

/** Attempts at a backup whose files keep changing under it before it fails. */
internal const val CHANGED_FILES_ATTEMPTS = 3

/** Runs [attempt] again, from its start, when files changed while it read them ([BackupFilesChangedException]). */
internal suspend fun <T> retryChangedFiles(attempts: Int = CHANGED_FILES_ATTEMPTS, attempt: suspend () -> T): T {
    repeat(attempts - 1) {
        try {
            return attempt()
        } catch (_: BackupFilesChangedException) {
            // Planned again from what is there now.
        }
    }
    return attempt()
}
