package dev.locus.core.data.backup

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * An earlier backup Locus kept because it couldn't be put back into the file the user picked after a manual backup
 * failed ([BackupNotRestoredException]). [name] is its file name in the recovery folder, [keptAt] when it was kept.
 */
data class RecoveryCopy(val name: String, val bytes: Long, val keptAt: Long)

/** There is no kept copy by that name (deleted meanwhile, or a name that isn't one); nothing was written. */
class RecoveryCopyMissingException(name: String) : FileNotFoundException("No kept copy called $name")

/**
 * Writing a kept copy into the picked file started but didn't end with the file holding exactly the copy (or it
 * couldn't be read back to check). The kept copy is still there. [replaced]: the picked file held something before
 * (or couldn't be read to tell), and that was written over, so the file is no use now.
 */
class RecoveryCopyNotSavedException(message: String, val replaced: Boolean, cause: Throwable? = null) : IOException(message, cause)

/**
 * The kept copies in [dir] (`filesDir/backup-recovery`, docs/design/backup.md): listing them, saving one to a file the
 * user picks, and deleting one. Only files directly inside [dir] are ever read or deleted. Call on an IO thread.
 */
internal class RecoveryCopies(val dir: File) {
    private val state = MutableStateFlow<List<RecoveryCopy>>(emptyList())

    /** The copies, newest first, as of the last [refresh]. */
    val copies: StateFlow<List<RecoveryCopy>> = state.asStateFlow()

    /** Reads [dir] again: after a manual backup (a copy may have been kept), a save and a delete. */
    fun refresh() {
        state.value = list()
    }

    private fun list(): List<RecoveryCopy> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(SUFFIX) }.orEmpty()
            .map { RecoveryCopy(it.name, it.length(), it.name.removeSuffix(SUFFIX).toLongOrNull() ?: it.lastModified()) }
            .sortedWith(compareByDescending<RecoveryCopy> { it.keptAt }.thenByDescending { it.name })

    /**
     * Copies the kept copy called [name] into [target], then reads [target] back and checks it holds exactly as many
     * bytes. Once writing has started, any failure, a different length or a file that can't be read back throws
     * [RecoveryCopyNotSavedException]. The kept copy is never deleted here. A new empty file the save dialog made is
     * deleted again when the save fails, a missing copy ([RecoveryCopyMissingException]) included. A provider that refuses
     * to open the file (or to replace what it holds) throws its own [IOException] before anything is written.
     */
    fun save(name: String, target: ManualBackupTarget) {
        val held = target.held()
        var saved = false
        try {
            val file = fileOf(name) ?: throw RecoveryCopyMissingException(name)
            val out = target.openOut(requireTruncate = held != Held.EMPTY)
            writeAndCheck(file, out, target, replaced = held != Held.EMPTY)
            saved = true
        } finally {
            if (!saved && held == Held.EMPTY) runCatching { target.delete() }
            refresh()
        }
    }

    /** [file] into [out], then [target] read back to count it; [replaced]: what [target] held before was written over. */
    private fun writeAndCheck(file: File, out: OutputStream, target: ManualBackupTarget, replaced: Boolean) {
        val expected = file.length()
        val written = copyAndCount(file, out, target, replaced)
        if (written != expected) throw RecoveryCopyNotSavedException("The saved file holds $written bytes, not $expected", replaced)
    }

    /** Writes [file] into [out] and returns how many bytes [target] holds after; any failure on the way is a failed save. */
    private fun copyAndCount(file: File, out: OutputStream, target: ManualBackupTarget, replaced: Boolean): Long {
        val failure = try {
            out.use { o -> file.inputStream().use { it.copyTo(o, BUFFER) } }
            return target.openIn().use(::count)
        } catch (e: IOException) {
            e
        } catch (e: SecurityException) {
            e
        }
        throw RecoveryCopyNotSavedException("The saved file couldn't be written or read back to check it", replaced, failure)
    }

    /** Deletes [copy], and the folder once it is empty. False when it wasn't there or couldn't be deleted. */
    fun delete(copy: RecoveryCopy): Boolean {
        val file = fileOf(copy.name)
        val deleted = file != null && file.delete()
        if (dir.listFiles().isNullOrEmpty()) dir.delete()
        refresh()
        return deleted
    }

    /** The kept copy called [name], only when it is a plain file directly inside [dir] (a name can't reach outside it). */
    private fun fileOf(name: String): File? {
        // A separator, "..", an absolute path or a link out of the folder ends up with another parent once resolved.
        if (!name.endsWith(SUFFIX)) return null
        val root = dir.canonicalFile
        val file = File(root, name).canonicalFile
        return file.takeIf { it.parentFile == root && it.isFile }
    }

    private fun count(input: InputStream): Long {
        val chunk = ByteArray(BUFFER)
        var total = 0L
        while (true) {
            val n = input.read(chunk)
            if (n < 0) return total
            total += n
        }
    }

    companion object {
        /** Each kept copy: `<millis>.locusbackup`, as [ManualBackup] names it. */
        const val SUFFIX = ".locusbackup"
        private const val BUFFER = 256 * 1024
    }
}
