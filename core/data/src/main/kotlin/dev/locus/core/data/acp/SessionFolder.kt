package dev.locus.core.data.acp

import dev.locus.core.agent.tools.Workspace
import dev.locus.core.data.remote.RemoteFs
import dev.locus.core.model.FileTrees
import java.io.File
import java.time.LocalDate

/** Puts copies of attached files into a coding agent's session folder: in the phone's workspace, or over SSH by SFTP. */
internal class SessionFolder(
    private val workspace: Workspace,
    /** Runs a block on an SSH host's files. */
    private val remote: suspend (hostId: String, block: suspend (RemoteFs) -> String) -> String,
) {
    /**
     * Streams [shot] into the session's dated attachments folder; returns the path the agent sees and, on the phone,
     * the copy. On the phone it's written as every write into the workspace is ([Workspace.write]): no folder on the
     * way may be a link, and the file is opened without following one, so a link Linux left at the name or a folder
     * swapped for one is refused rather than written through; a name taken by anything, a dangling link too, is skipped.
     * A copy that is stopped or fails halfway doesn't stay.
     */
    suspend fun copy(where: ExternalWhere, shot: AttachSnapshot, name: String, day: LocalDate): Pair<String, File?> = when (where) {
        is ExternalWhere.Phone -> {
            val rel = listOf(where.folder, AttachPlanner.folderFor(day)).filter { it.isNotEmpty() }.joinToString("/")
            require(rel.split('/').none { it == ".." }) { "$rel climbs out of the workspace" }
            // Not canonicalised: a folder on the way that is a link must be seen as one by the write, not resolved away.
            val dir = File(workspace.base, rel)
            val target = File(dir, AttachPlanner.freeName(AgentAttachments.safeName(name)) { FileTrees.exists(File(dir, it)) })
            writeNew(target, shot)
            "${ProjectFiles.GUEST_ROOT}/${workspace.stored(target)}" to target
        }
        is ExternalWhere.Ssh -> remote(where.hostId) { fs ->
            val dir = "${where.cwd.trimEnd('/')}/${AttachPlanner.folderFor(day)}"
            fs.mkdirs(dir)
            val there = fs.list(dir).orEmpty().map { it.name }.toSet()
            val free = AttachPlanner.freeName(AgentAttachments.safeName(name)) { it in there }
            fs.upload("$dir/$free", shot::open, executable = false)
            "$dir/$free"
        } to null
    }

    /** [shot] written to the new file [target], which goes again when that fails; one that is there already is left alone. */
    private fun writeNew(target: File, shot: AttachSnapshot) {
        var made = false
        var whole = false
        try {
            workspace.write(target, createNew = true) { out ->
                made = true
                shot.open().use { it.copyTo(out, COPY_BUFFER) }
            }
            whole = true
        } finally {
            if (made && !whole) FileTrees.delete(target)
        }
    }

    private companion object {
        const val COPY_BUFFER = 256 * 1024
    }
}
