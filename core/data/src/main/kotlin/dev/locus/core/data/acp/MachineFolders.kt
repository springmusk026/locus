package dev.locus.core.data.acp

import dev.locus.core.agent.ToolException
import dev.locus.core.data.remote.RemoteEntry
import dev.locus.core.data.remote.RemoteSync
import dev.locus.core.data.ssh.SshService
import org.connectbot.sshlib.SftpClient
import org.connectbot.sshlib.SftpResult
import javax.inject.Inject
import javax.inject.Singleton

/** A folder on a machine as the folder browser shows it: its real [path], and the names of the [folders] in it. */
data class MachineFolder(val path: String, val folders: List<String>, val home: Boolean = false, /** More than [folders] are there. */ val more: Boolean = false) {
    /** The folder above; null at the top. */
    val parent: String? get() = path.takeIf { it != "/" }?.substringBeforeLast('/')?.ifEmpty { "/" }

    fun child(name: String): String = if (path == "/") "/$name" else "$path/$name"
}

/** Lists the folders on an SSH machine, for picking where an agent works there. It changes nothing. */
@Singleton
class MachineFolders @Inject constructor(private val ssh: SshService) {
    /**
     * Connects to [hostId] once and runs [block] with what lists a folder there (null: the login's home folder). Throws
     * as [SshService.withClient] does; the lister throws [ToolException] for a folder it can't read.
     */
    suspend fun browse(hostId: String, block: suspend (list: suspend (path: String?) -> MachineFolder) -> Unit) {
        ssh.withClient(hostId) { client, _ ->
            val sftp = client.openSftp().orThrow("SFTP")
            try {
                val home = sftp.realpath(".").orThrow(".")
                block { path -> list(sftp, path ?: home, home) }
            } finally {
                runCatching { sftp.close() }
            }
        }
    }

    private suspend fun list(sftp: SftpClient, asked: String, home: String): MachineFolder {
        // The real path, so a link shows where it leads and "up" goes where the machine goes.
        val path = sftp.realpath(asked).orThrow(asked)
        val entries = dev.locus.core.data.remote.SftpFs(sftp).list(path) ?: throw ToolException("$path isn't there any more.")
        var links = 0
        val folders = entries.filter { e ->
            RemoteSync.isSafeName(e.name) && e.name.none { it.isISOControl() } && when (e.kind) {
                RemoteEntry.Kind.DIR -> true
                RemoteEntry.Kind.FILE -> false
                // A link to a folder is one to open; each costs a round trip, so only so many are asked about.
                RemoteEntry.Kind.OTHER -> links++ < MAX_LINKS && leadsToFolder(sftp, if (path == "/") "/${e.name}" else "$path/${e.name}")
            }
        }.map { it.name }.sortedWith(ORDER)
        return MachineFolder(path, folders.take(MAX_FOLDERS), home = path == home, more = folders.size > MAX_FOLDERS)
    }

    private suspend fun leadsToFolder(sftp: SftpClient, path: String): Boolean {
        val mode = (sftp.stat(path) as? SftpResult.Success)?.value?.permissions ?: return false
        return mode and TYPE_BITS == FOLDER_BITS
    }

    private fun <T> SftpResult<T>.orThrow(what: String): T = when (this) {
        is SftpResult.Success -> value
        is SftpResult.ServerError -> throw ToolException("$what: ${message.ifBlank { statusCode.toString() }}")
        is SftpResult.ProtocolError -> throw ToolException("SFTP: $message")
        else -> throw ToolException("SFTP: $this")
    }

    private companion object {
        const val MAX_FOLDERS = 500
        const val MAX_LINKS = 50
        const val TYPE_BITS = 0xF000
        const val FOLDER_BITS = 0x4000

        /** By name whatever the case, hidden folders last. */
        val ORDER = compareBy<String>({ it.startsWith('.') }, { it.lowercase() }, { it })
    }
}
