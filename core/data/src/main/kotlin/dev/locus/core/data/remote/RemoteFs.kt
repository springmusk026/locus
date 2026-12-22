package dev.locus.core.data.remote

import dev.locus.core.agent.ToolException
import org.connectbot.sshlib.SftpAttributes
import org.connectbot.sshlib.SftpClient
import org.connectbot.sshlib.SftpOpenFlag
import org.connectbot.sshlib.SftpResult
import org.connectbot.sshlib.SftpStatusCode
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream
import java.io.OutputStream

/**
 * A file on the machine: size, modification time (seconds) and permission bits. [folder]: a folder is there. Where the
 * sync expects a file, a folder means "no such file here": it is never hashed, downloaded or removed as one.
 */
data class RemoteStat(val size: Long, val mtime: Long, val executable: Boolean, val folder: Boolean = false)

/** One entry of a remote folder listing. */
data class RemoteEntry(val name: String, val kind: Kind, val stat: RemoteStat) {
    enum class Kind { FILE, DIR, OTHER }
}

/** What a sync's upload expects to find at its path on the machine ([RemoteFs.upload]). */
sealed interface Expected {
    /** No file may be there: a path the last agreed state doesn't know, or one gone from the machine since. */
    data object Nothing : Expected

    /** The file with this size and modification time (seconds), the one the sync checked. */
    data class Stat(val size: Long, val mtime: Long) : Expected {
        fun matches(stat: RemoteStat) = !stat.folder && stat.size == size && stat.mtime == mtime
    }
}

/** An upload found another file at [path] than it [Expected]; nothing was replaced or deleted. */
class RemoteChangedException(val path: String) : java.io.IOException("$path changed on the machine meanwhile, so it wasn't replaced.")

/** A folder was to be made at or under [path], where the machine has a file (or a link to one): nothing was made. */
class FileInTheWayException(val path: String) :
    java.io.IOException("SFTP: $path is a file on the machine, so no folder can be made there; nothing was changed.")

/** The file operations a project sync needs on the machine. Absolute paths. */
interface RemoteFs {
    /** The folder's entries, or null when it doesn't exist. */
    suspend fun list(dir: String): List<RemoteEntry>?

    suspend fun stat(path: String): RemoteStat?

    /**
     * Writes what [source] opens to [path] through a temporary file renamed into place, so a reader never
     * sees half of it, and a failure at any step leaves the old file (or none) at [path], never a gap.
     */
    suspend fun upload(path: String, source: () -> InputStream, executable: Boolean): RemoteStat

    /**
     * [upload], but only over what [expected] says is at [path]: anything else there throws [RemoteChangedException]
     * and stays as it is. The default doesn't check (a machine that can't tell).
     */
    suspend fun upload(path: String, source: () -> InputStream, executable: Boolean, expected: Expected): RemoteStat =
        upload(path, source, executable)

    /**
     * Puts back what an [upload] to [path] cut off midway left behind: the old file it had moved aside, but only when
     * that is what the upload [replaced] (its stamps) with the [knownHash]; any other backup is moved to a free name.
     * Nothing by default.
     */
    suspend fun recover(path: String, replaced: Expected, knownHash: String?) = Unit

    /** Copies [path] into [sink], at most [maxBytes]; returns how many bytes were read. */
    suspend fun download(path: String, sink: OutputStream, maxBytes: Long): Long

    /** Reads [path] from [offset]: the bytes added since a previous read (a growing log). */
    suspend fun readFrom(path: String, offset: Long, maxBytes: Int): ByteArray

    suspend fun mkdirs(path: String)

    suspend fun remove(path: String)

    /** Renames [from] to [to], a file or a folder; throws when the machine refuses (a v3 rename refuses an existing target). */
    suspend fun rename(from: String, to: String): Unit = throw java.io.IOException("SFTP: this machine can't rename $from.")

    /** Removes the folder [path] if it is empty: false when it isn't, or the machine refuses. */
    suspend fun removeFolder(path: String): Boolean = false
}

/** [RemoteFs] over an SFTP session (sshlib), on a connection [dev.locus.core.data.ssh.SshService] verified. */
class SftpFs(
    private val sftp: SftpClient,
    /** How long [SftpReplace]'s renames may take together before the connection counts as gone. Tests shorten it. */
    private val renameTimeoutMs: Long = RENAME_TIMEOUT_MS,
) : RemoteFs {
    override suspend fun list(dir: String): List<RemoteEntry>? {
        val entries = when (val r = sftp.listdir(dir)) {
            is SftpResult.Success -> r.value
            is SftpResult.ServerError -> if (r.statusCode == SftpStatusCode.NO_SUCH_FILE) return null else throw fail(r, dir)
            else -> throw fail(r, dir)
        }
        return entries.filter { it.filename != "." && it.filename != ".." }.map { e ->
            val perms = e.attrs.permissions ?: 0
            val kind = when (perms and S_IFMT) {
                S_IFDIR -> RemoteEntry.Kind.DIR
                S_IFREG -> RemoteEntry.Kind.FILE
                // No type bits: the long name says (some servers leave them out).
                0 -> if (e.longname.startsWith("d")) RemoteEntry.Kind.DIR else if (e.longname.startsWith("-")) RemoteEntry.Kind.FILE else RemoteEntry.Kind.OTHER
                else -> RemoteEntry.Kind.OTHER
            }
            RemoteEntry(e.filename, kind, e.attrs.toStat())
        }
    }

    /** [path]'s stat, or null only when the machine says there is no such file; any other failure throws, it is not "missing". */
    override suspend fun stat(path: String): RemoteStat? = when (val r = sftp.lstat(path)) {
        is SftpResult.Success -> r.value.toStat()
        is SftpResult.ServerError ->
            if (r.statusCode == SftpStatusCode.NO_SUCH_FILE) null else throw java.io.IOException(fail(r, path).message, null)
        else -> throw java.io.IOException(fail(r, path).message, null)
    }

    override suspend fun upload(path: String, source: () -> InputStream, executable: Boolean): RemoteStat =
        upload(path, source, modeOf(executable))

    override suspend fun upload(path: String, source: () -> InputStream, executable: Boolean, expected: Expected): RemoteStat =
        upload(path, source, modeOf(executable), expected)

    /** [upload] with the file's permission bits given: [mode] (e.g. a replaced file's own). */
    suspend fun upload(path: String, source: () -> InputStream, mode: Int): RemoteStat = upload(path, source, mode, null)

    /** Writes the part file and puts it at [path]; with [expected], only over that ([SftpReplace]). */
    private suspend fun upload(path: String, source: () -> InputStream, mode: Int, expected: Expected?): RemoteStat {
        val dir = path.substringBeforeLast('/')
        val name = path.substringAfterLast('/')
        val tmp = "$dir/$PART_PREFIX$name"
        val placed: RemoteStat?
        try {
            val handle = sftp.open(tmp, setOf(SftpOpenFlag.WRITE, SftpOpenFlag.CREATE, SftpOpenFlag.TRUNCATE)).orThrow(tmp)
            try {
                source().use { input -> SftpTransfer.write(sftp, handle, input) { fail(it, tmp) } }
            } finally {
                withContext(NonCancellable) { sftp.close(handle) }
            }
            sftp.setstat(tmp, SftpAttributes(null, null, null, mode and 0b111_111_111, null, null)).orThrow(tmp)
            // For the sync, what it placed: a rename keeps size and mtime, and a stat of [path] afterwards could see a
            // file someone put there since, which would then count as agreed and be overwritten later.
            placed = if (expected != null) written(tmp) else null
            SftpReplace(sftp, this, renameTimeoutMs).replace(tmp, path, "$dir/$OLD_PREFIX$name", expected)
        } catch (e: Throwable) {
            // Whatever failed, the half-written or unplaced copy doesn't stay behind. The old file is untouched.
            // Bounded: on a dead connection this would otherwise wait forever, and Stop with it.
            withContext(NonCancellable) { withTimeoutOrNull(renameTimeoutMs) { sftp.remove(tmp) } }
            throw e
        }
        return placed ?: written(path)
    }

    private suspend fun written(path: String) = stat(path) ?: throw ToolException("SFTP: $path is missing right after it was written.")

    /** As [SftpReplace.recover]: a backup goes back only when it is what was [replaced], with the [knownHash]. */
    override suspend fun recover(path: String, replaced: Expected, knownHash: String?) =
        SftpReplace(sftp, this, renameTimeoutMs).recover(path, replaced, knownHash)

    private fun modeOf(executable: Boolean) = if (executable) 0b111_101_101 else 0b110_100_100

    /** What [path] is, following a link (the path the user named), or null when it doesn't exist. */
    suspend fun kind(path: String): RemoteEntry.Kind? = when (val r = sftp.stat(path)) {
        is SftpResult.Success -> when ((r.value.permissions ?: 0) and S_IFMT) {
            S_IFDIR -> RemoteEntry.Kind.DIR
            S_IFREG -> RemoteEntry.Kind.FILE
            else -> RemoteEntry.Kind.OTHER
        }
        else -> null
    }

    /** [path]'s permission bits, or null when it doesn't exist. */
    suspend fun mode(path: String): Int? = (sftp.stat(path) as? SftpResult.Success)?.value?.permissions?.and(0b111_111_111)

    override suspend fun download(path: String, sink: OutputStream, maxBytes: Long): Long {
        val handle = sftp.open(path, setOf(SftpOpenFlag.READ)).orThrow(path)
        try {
            val size = (sftp.fstat(handle) as? SftpResult.Success)?.value?.size ?: 0L
            return SftpTransfer.read(sftp, handle, 0, maxBytes, size, { fail(it, path) }) { sink.write(it) }
        } finally {
            withContext(NonCancellable) { sftp.close(handle) }
        }
    }

    override suspend fun readFrom(path: String, offset: Long, maxBytes: Int): ByteArray {
        val handle = when (val r = sftp.open(path, setOf(SftpOpenFlag.READ))) {
            is SftpResult.Success -> r.value
            else -> return ByteArray(0)
        }
        val out = java.io.ByteArrayOutputStream()
        try {
            val size = (sftp.fstat(handle) as? SftpResult.Success)?.value?.size ?: 0L
            SftpTransfer.read(sftp, handle, offset, maxBytes.toLong(), size, { fail(it, path) }) { out.write(it) }
        } finally {
            withContext(NonCancellable) { sftp.close(handle) }
        }
        return out.toByteArray()
    }

    /**
     * Makes [path] and any missing folders above it. The common cases cost one round trip: the folder
     * exists, or only it is missing. Otherwise it walks up to the nearest folder that exists and makes
     * the rest from there, never stat-ing every folder from `/` down. A file at [path] or at the nearest
     * one that exists throws [FileInTheWayException]; a link to a folder is followed.
     */
    override suspend fun mkdirs(path: String) {
        val parts = path.split('/').filter { it.isNotEmpty() }
        val at = { n: Int -> "/" + parts.take(n).joinToString("/") }
        var have = parts.size
        var kind = if (have == 0) RemoteEntry.Kind.DIR else kindAt(at(have))
        while (kind == null) {
            have--
            kind = if (have == 0) RemoteEntry.Kind.DIR else kindAt(at(have))
        }
        if (kind != RemoteEntry.Kind.DIR) throw FileInTheWayException(at(have))
        for (i in have + 1..parts.size) {
            when (val r = sftp.mkdir(at(i))) {
                is SftpResult.Success -> Unit
                // Made meanwhile (a parallel upload into the same folder): fine.
                else -> if (stat(at(i)) == null) throw fail(r, at(i))
            }
        }
    }

    /** What is at [path] (a link followed), or null when nothing is; type bits a server leaves out count as a folder, as before. */
    private suspend fun kindAt(path: String): RemoteEntry.Kind? {
        val mode = when (val r = sftp.lstat(path)) {
            is SftpResult.Success -> r.value.permissions ?: 0
            is SftpResult.ServerError -> if (r.statusCode == SftpStatusCode.NO_SUCH_FILE) return null else throw java.io.IOException(fail(r, path).message, null)
            else -> throw java.io.IOException(fail(r, path).message, null)
        }
        return when (mode and S_IFMT) {
            0, S_IFDIR -> RemoteEntry.Kind.DIR
            S_IFLNK -> kind(path) ?: RemoteEntry.Kind.OTHER
            S_IFREG -> RemoteEntry.Kind.FILE
            else -> RemoteEntry.Kind.OTHER
        }
    }

    override suspend fun remove(path: String) {
        sftp.remove(path)
    }

    override suspend fun rename(from: String, to: String) {
        sftp.rename(from, to).orThrow(from)
    }

    /** rmdir; after a refusal (not empty, or in use) it counts as removed only when it is gone. */
    override suspend fun removeFolder(path: String): Boolean = sftp.rmdir(path) is SftpResult.Success || list(path) == null

    private fun SftpAttributes.toStat() =
        RemoteStat(size ?: 0, (mtime ?: 0).toLong(), ((permissions ?: 0) and 0b001_001_001) != 0, ((permissions ?: 0) and S_IFMT) == S_IFDIR)

    internal fun <T> SftpResult<T>.orThrow(path: String): T = when (this) {
        is SftpResult.Success -> value
        else -> throw fail(this, path)
    }

    internal fun fail(r: SftpResult<*>, path: String) = ToolException(
        when (r) {
            is SftpResult.ServerError -> "SFTP: $path: ${r.message.ifBlank { r.statusCode.toString() }}"
            is SftpResult.ProtocolError -> "SFTP protocol error on $path: ${r.message}"
            else -> "SFTP failed on $path: $r"
        },
    )

    companion object {
        /** An upload's temporary file, next to its target until it's renamed into place. */
        const val PART_PREFIX = ".locus-part-"

        /** The old file while an upload replaces it; deleted once the new one is in place. */
        const val OLD_PREFIX = ".locus-old-"

        /** The moved-aside name of a file or folder while the sync renames it in case only ([SyncCaseRename]). */
        const val CASE_PREFIX = ".locus-old-case-"

        /** [SftpReplace]'s renames together, in milliseconds: past this the connection is taken as gone. */
        internal const val RENAME_TIMEOUT_MS = 20_000L

        private const val S_IFMT = 0xF000
        private const val S_IFDIR = 0x4000
        private const val S_IFREG = 0x8000
        private const val S_IFLNK = 0xA000
    }
}
