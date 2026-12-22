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
 */
internal class SftpReplace(private val sftp: SftpClient, private val fs: SftpFs, private val timeoutMs: Long) {
    suspend fun replace(tmp: String, path: String, backup: String, expected: Expected?) {
        val done = withContext(NonCancellable) {
            withTimeoutOrNull(timeoutMs) {
                steps(tmp, path, backup, expected)
                true
            }
        }
        if (done == null) throw java.io.IOException("SFTP: putting $path in place took over ${timeoutMs / MS_PER_S} s; the connection seems gone.")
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
            moveAside(backup)
        }
    }

    private suspend fun moveAside(backup: String) {
        val dir = backup.substringBeforeLast('/')
        val name = backup.substringAfterLast('/').removePrefix(SftpFs.OLD_PREFIX)
        var n = 1
        while (fs.stat("$dir/${SftpFs.OLD_PREFIX}$n-$name") != null) {
            if (++n > MAX_ASIDE) throw ToolException("SFTP: too many old copies of $name in $dir; move some away.")
        }
        with(fs) { sftp.rename(backup, "$dir/${SftpFs.OLD_PREFIX}$n-$name").orThrow(backup) }
    }

    private suspend fun putBack(backup: String, path: String, why: String) {
        val back = sftp.rename(backup, path)
        if (back !is SftpResult.Success) {
            throw ToolException("SFTP: couldn't put the new $path in place ($why), nor the old one back; it is at $backup.")
        }
    }

    private fun describe(r: SftpResult<*>) = when (r) {
        is SftpResult.ServerError -> r.message.ifBlank { r.statusCode.toString() }
        else -> r.toString()
    }

    private companion object {
        const val MS_PER_S = 1000
        const val MAX_ASIDE = 1000
    }
}
