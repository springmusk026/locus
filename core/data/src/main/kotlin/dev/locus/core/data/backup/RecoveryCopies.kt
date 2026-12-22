package dev.locus.core.data.backup

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/**
 * An earlier backup Locus kept because it couldn't be put back into the file the user picked after a manual backup
 * failed ([BackupNotRestoredException]). [name] is its file name in the recovery folder, [keptAt] when it was kept.
 */
data class RecoveryCopy(val name: String, val bytes: Long, val keptAt: Long)

/** The saved file didn't hold the whole copy afterwards (or couldn't be read back to check). The copy is still kept. */
class RecoveryCopyNotSavedException(message: String, cause: Throwable? = null) : IOException(message, cause)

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
     * Copies [copy]'s bytes into [target], then reads [target] back and checks it holds exactly as many: anything else,
     * or a file that can't be read back, throws [RecoveryCopyNotSavedException]. The kept copy is never deleted here; a
     * new empty file the save dialog made is deleted again when the save fails.
     */
    fun save(copy: RecoveryCopy, target: ManualBackupTarget) {
        val file = fileOf(copy) ?: throw FileNotFoundException("The kept copy isn't there any more")
        val held = target.held()
        var saved = false
        try {
            target.openOut(requireTruncate = held != Held.EMPTY).use { out -> file.inputStream().use { it.copyTo(out, BUFFER) } }
            val written = try {
                target.openIn().use(::count)
            } catch (e: IOException) {
                throw RecoveryCopyNotSavedException("The saved file can't be read back to check it", e)
            } catch (e: SecurityException) {
                throw RecoveryCopyNotSavedException("The saved file can't be read back to check it", e)
            }
            if (written != file.length()) throw RecoveryCopyNotSavedException("The saved file holds $written bytes, not ${file.length()}")
            saved = true
        } finally {
            if (!saved && held == Held.EMPTY) runCatching { target.delete() }
            refresh()
        }
    }

    /** Deletes [copy], and the folder once it is empty. False when it wasn't there or couldn't be deleted. */
    fun delete(copy: RecoveryCopy): Boolean {
        val file = fileOf(copy)
        val deleted = file != null && file.delete()
        if (dir.listFiles().isNullOrEmpty()) dir.delete()
        refresh()
        return deleted
    }

    /** [copy]'s file, only when it is a plain file directly inside [dir] (a name can't reach outside it). */
    private fun fileOf(copy: RecoveryCopy): File? {
        val name = copy.name
        if (name.isEmpty() || '/' in name || '\\' in name || name == "." || name == ".." || !name.endsWith(SUFFIX)) return null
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
