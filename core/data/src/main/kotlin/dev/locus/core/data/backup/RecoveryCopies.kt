package dev.locus.core.data.backup

import kotlinx.coroutines.CancellationException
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
 * couldn't be read back to check). The kept copy is still there; the incomplete file is deleted if it can be.
 */
class RecoveryCopyNotSavedException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * The picked file already holds something (or couldn't be read to tell). A kept copy is only ever saved to a new file,
 * so nothing was written and the file wasn't changed or deleted.
 */
class RecoveryCopyTargetNotEmptyException : IOException("The chosen file isn't new and empty; it was left as it was")

/**
 * The kept copies in [dir] (`filesDir/backup-recovery`, docs/design/backup.md): listing them, saving one to a file the
 * user picks, and deleting one. Only files directly inside [dir] are ever read or deleted. Call on an IO thread.
 */
internal class RecoveryCopies(val dir: File) {
    private val state = MutableStateFlow<List<RecoveryCopy>>(emptyList())

    /** The copies, newest first, as of the last [refresh]. */
    val copies: StateFlow<List<RecoveryCopy>> = state.asStateFlow()

    private val lock = Any()

    /**
     * Reads [dir] again: after a manual backup (a copy may have been kept), a save and a delete. Read and published
     * under one lock, so an older listing can't replace a newer one.
     */
    fun refresh() {
        synchronized(lock) { state.value = list() }
    }

    private fun list(): List<RecoveryCopy> =
        // A link out of the folder isn't one ([inside]).
        dir.listFiles { f -> f.isFile && inside(f.name) != null }.orEmpty()
            .map { RecoveryCopy(it.name, it.length(), it.name.removeSuffix(SUFFIX).toLongOrNull() ?: it.lastModified()) }
            .sortedWith(compareByDescending<RecoveryCopy> { it.keptAt }.thenByDescending { it.name })

    /**
     * Copies the kept copy called [name] into [target], then reads [target] back and checks it holds exactly as many
     * bytes. Only a new, empty file is written to: one that holds something, or can't be read to tell, throws
     * [RecoveryCopyTargetNotEmptyException] before it is opened, and is left as it was. Once writing has started, any
     * failure, a different length or a file that can't be read back throws [RecoveryCopyNotSavedException]. A provider
     * that refuses to open the file throws its own [IOException] before anything is written. On any failure past the
     * emptiness check the file is deleted again (if it can be), a missing copy ([RecoveryCopyMissingException]) included.
     * The kept copy is never deleted here.
     */
    fun save(name: String, target: ManualBackupTarget) {
        // Never written over: a file with something in it (or that can't be read to tell) isn't even opened.
        if (target.held() != Held.EMPTY) throw RecoveryCopyTargetNotEmptyException()
        var saved = false
        try {
            val file = copyFile(name)
            val out = target.openOut(requireTruncate = false)
            val written = copyAndCount(file, out, target)
            if (written != file.length()) throw RecoveryCopyNotSavedException("The saved file holds $written bytes, not ${file.length()}")
            saved = true
        } finally {
            if (!saved) runCatching { target.delete() }
            refresh()
        }
    }

    /** Writes [file] into [out] and returns how many bytes [target] holds after; any failure on the way is a failed save. */
    @Suppress("TooGenericExceptionCaught") // Once writing has started, whatever stops it means the file isn't the copy.
    private fun copyAndCount(file: File, out: OutputStream, target: ManualBackupTarget): Long = try {
        out.use { o -> file.inputStream().use { it.copyTo(o, BUFFER) } }
        target.openIn().use(::count)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw RecoveryCopyNotSavedException("The saved file couldn't be written or read back to check it", e)
    }

    /**
     * Deletes [copy], and the folder once it is empty. True when it is gone, also when it already was; false when the
     * name isn't one of the folder's files or it couldn't be deleted.
     */
    fun delete(copy: RecoveryCopy): Boolean {
        val file = inside(copy.name)
        val deleted = when {
            file == null -> false
            !file.exists() -> true
            else -> file.isFile && file.delete()
        }
        if (dir.listFiles().isNullOrEmpty()) dir.delete()
        refresh()
        return deleted
    }

    /**
     * The kept copy called [name], only when it is a plain file directly inside [dir] (a name can't reach outside it);
     * [RecoveryCopyMissingException] otherwise.
     */
    private fun copyFile(name: String): File = inside(name)?.takeIf { it.isFile } ?: throw RecoveryCopyMissingException(name)

    /** Where [name] resolves, only when that is directly inside [dir]; it needn't exist. */
    private fun inside(name: String): File? {
        // A separator, "..", an absolute path or a link out of the folder ends up with another parent once resolved.
        if (!name.endsWith(SUFFIX)) return null
        val root = dir.canonicalFile
        val file = File(root, name).canonicalFile
        return file.takeIf { it.parentFile == root }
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
