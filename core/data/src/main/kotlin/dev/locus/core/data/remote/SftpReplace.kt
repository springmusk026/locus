package dev.locus.core.data.remote

import dev.locus.core.agent.ToolException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.sshlib.SftpClient
import org.connectbot.sshlib.SftpResult

/**
 * Puts an uploaded part file at its path for [SftpFs], never leaving the path missing on a failure. sshlib has no
 * `posix-rename@openssh.com` (its SFTP client sends only v3 requests), and a v3 rename refuses an existing target. So:
 * try the plain rename (a new file); otherwise move the old file to its backup name, rename the part into place, and
 * only then delete the backup. If the second rename fails, the backup goes back.
 *
 * With an [Expected] (the project sync), only that is replaced: a file where none was expected, or an old file whose
 * stamps aren't the expected ones, throws [RemoteChangedException] and stays. A leftover backup that isn't the
 * expected file is moved to a free `.locus-old-<n>-` name rather than deleted. Without one (`sftp_upload`), as before.
 *
 * The renames run together, never split by a cancel (Stop), within [timeoutMs] so a dead connection can't hang it.
 *
 * [recover] finishes what an upload cut off between the renames left: the backup goes back only when it is the file
 * that upload replaced (#830). A backup left from an older failure must never take the place of a newer file.
 */
internal class SftpReplace(private val sftp: SftpClient, private val fs: SftpFs, private val timeoutMs: Long) {
    suspend fun replace(tmp: String, path: String, backup: String, expected: Expected?) = together("putting $path in place") {
        steps(tmp, path, backup, expected)
    }

    /**
     * Removes [path] if it is the [expected] file; whether no file is there now. It is moved to its backup name first and
     * looked at there, where no program edits it by its name any more; another file goes back. [recover] puts back what
     * was cut off in between.
     */
    suspend fun remove(path: String, expected: Expected.Stat): Boolean = together("deleting $path") { removeSteps(path, expected) }

    private suspend fun <T : Any> together(what: String, block: suspend () -> T): T =
        withContext(NonCancellable) { withTimeoutOrNull(timeoutMs) { block() } }
            ?: throw java.io.IOException("SFTP: $what took over ${timeoutMs / MS_PER_S} s; the connection seems gone.")

    private suspend fun removeSteps(path: String, expected: Expected.Stat): Boolean {
        val backup = path.substringBeforeLast('/') + "/" + SftpFs.OLD_PREFIX + path.substringAfterLast('/')
        var moved = sftp.rename(path, backup) is SftpResult.Success
        if (!moved && fs.stat(backup) != null) {
            // An older leftover has the name: it may be the only copy of something.
            fs.moveAside(backup)
            moved = sftp.rename(path, backup) is SftpResult.Success
        }
        val gone = moved && fs.stat(backup)?.let(expected::matches) == true && sftp.remove(backup) is SftpResult.Success
        if (moved && !gone) putBack(backup, path, "it changed on the machine meanwhile, or can't be deleted")
        // Refused: it stays, unless it was gone already.
        return gone || (!moved && fs.stat(path)?.folder != false)
    }

    private suspend fun steps(tmp: String, path: String, backup: String, expected: Expected?) {
        val plain = sftp.rename(tmp, path)
        if (plain is SftpResult.Success) return
        if (expected == Expected.Nothing) throw refusedNew(plain, path)
        clearBackup(backup, expected)
        with(fs) { sftp.rename(path, backup).orThrow(path) }
        if (expected is Expected.Stat) checkMoved(backup, path, expected)
        val second = sftp.rename(tmp, path)
        if (second !is SftpResult.Success) {
            putBack(backup, path, describe(second))
            throw fs.fail(second, path)
        }
        // The new file is in place; a backup that won't go is only clutter, which the sync skips.
        sftp.remove(backup)
    }

    /** The file just moved aside must be the [expected] one; another goes back and is left. */
    private suspend fun checkMoved(backup: String, path: String, expected: Expected.Stat) {
        if (fs.stat(backup)?.let(expected::matches) == true) return
        putBack(backup, path, "it changed on the machine meanwhile")
        throw RemoteChangedException(path)
    }

    /** Why the plain rename of a new file was refused: something is at [path] now, or a real failure. */
    private suspend fun refusedNew(r: SftpResult<*>, path: String): Exception =
        if (fs.stat(path) != null) RemoteChangedException(path) else fs.fail(r, path)

    /**
     * A backup left by an earlier failure would make the next rename fail. It is deleted when it is the expected file
     * (or nothing was expected); otherwise it may be the only copy of something, so it moves to a free name.
     */
    private suspend fun clearBackup(backup: String, expected: Expected?) {
        val old = fs.stat(backup) ?: return
        if (expected !is Expected.Stat || expected.matches(old)) {
            with(fs) { sftp.remove(backup).orThrow(backup) }
        } else {
            fs.moveAside(backup)
        }
    }

    /**
     * With nothing at [path] and a backup next to it, the backup goes back only when the upload had [replaced] a file
     * with its stamps and the backup has the content the state knew ([knownHash]), or when the backup is newer than that
     * file: an edit made there just before the rename, which the sync then sees as changed on both sides. Otherwise it is moved to a free
     * `.locus-old-<n>-` name, never deleted: it may be the only copy of something. The part file goes either way.
     */
    suspend fun recover(path: String, replaced: Expected, knownHash: String?) {
        val dir = path.substringBeforeLast('/')
        val name = path.substringAfterLast('/')
        val backup = "$dir/${SftpFs.OLD_PREFIX}$name"
        val old = if (fs.stat(path) == null) fs.stat(backup) else null
        if (old != null) {
            val same = replaced is Expected.Stat && replaced.matches(old) && knownHash != null && fs.hashOf(backup) == knownHash
            // Changed on the machine right before it was moved: newer than what was to be replaced, so no old leftover.
            val ours = same || (replaced is Expected.Stat && !old.folder && replaced.mtime in 1 until old.mtime)
            if (ours) with(fs) { sftp.rename(backup, path).orThrow(backup) } else fs.moveAside(backup)
        }
        sftp.remove("$dir/${SftpFs.PART_PREFIX}$name")
    }

    private suspend fun putBack(backup: String, path: String, why: String) {
        val back = sftp.rename(backup, path)
        if (back !is SftpResult.Success) {
            throw ToolException("SFTP: couldn't put the machine's own $path back ($why); it is at $backup.")
        }
    }

    private fun describe(r: SftpResult<*>) = when (r) {
        is SftpResult.ServerError -> r.message.ifBlank { r.statusCode.toString() }
        else -> r.toString()
    }

    private companion object {
        const val MS_PER_S = 1000
    }
}

/** At most this many old copies of one name are kept aside ([moveAside]). */
private const val MAX_ASIDE = 1000

/** Moves [backup] (a `.locus-` name, a file or a folder) to the first free `.locus-old-<n>-` name next to it, never deleting it. */
internal suspend fun RemoteFs.moveAside(backup: String) {
    val dir = backup.substringBeforeLast('/')
    val name = backup.substringAfterLast('/').removePrefix(SftpFs.OLD_PREFIX)
    var n = 1
    while (stat("$dir/${SftpFs.OLD_PREFIX}$n-$name") != null) {
        if (++n > MAX_ASIDE) throw ToolException("SFTP: too many old copies of $name in $dir; move some away.")
    }
    rename(backup, "$dir/${SftpFs.OLD_PREFIX}$n-$name")
}
