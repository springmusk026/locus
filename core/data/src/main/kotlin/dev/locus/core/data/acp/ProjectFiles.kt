package dev.locus.core.data.acp

import dev.locus.core.agent.ToolException
import dev.locus.core.agent.tools.ChangeOwner
import dev.locus.core.agent.tools.ChangeRecorder
import dev.locus.core.agent.tools.FileChange
import dev.locus.core.agent.tools.WholeFileWrite
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.model.BoundedRead
import dev.locus.core.model.NoFollowFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File

/**
 * fs/read_text_file and fs/write_text_file for an agent in Locus's Linux (docs/design/external-agents.md,
 * "Files"). The agent names absolute paths as it sees them (`/workspace/<project>/src/a.kt`); only paths
 * inside the session's folder are served, and never through a link out of it ([Workspace.resolveStored]
 * refuses those). `.git` and `.locus` aren't written; files that steer the agent or the project's tooling
 * ([asksFirst]) are written only after the user allows it. Each write keeps the old version in the
 * workspace trash and is recorded as the turn's change, so it shows on the changes card with Undo.
 */
class ProjectFiles(
    private val workspace: Workspace,
    private val recorder: ChangeRecorder,
) : ExternalFiles {

    override suspend fun read(chatId: String, cwd: String, path: String, line: Int?, limit: Int?): String = withContext(Dispatchers.IO) {
        val file = resolve(cwd, path, write = false)
        if (!file.isFile) throw AcpException(AcpException.RESOURCE_NOT_FOUND, "No such file: $path")
        val tooLarge = { AcpException(AcpException.INVALID_PARAMS, "$path is larger than ${MAX_READ / BYTES_PER_MB} MB.") }
        if (file.length() > MAX_READ) throw tooLarge()
        // Opened without following a link swapped in since the path was checked (#542), and capped again
        // as it's read, since the file can grow in between.
        val bytes = try {
            NoFollowFiles.readStream(workspace.base, file) { BoundedRead.atMost(it, MAX_READ) }
        } catch (e: java.io.IOException) {
            throw AcpException(AcpException.INTERNAL_ERROR, e.message ?: "Couldn't read $path.").apply { initCause(e) }
        } ?: throw tooLarge()
        val text = bytes.decodeToString()
        if (line == null && limit == null) return@withContext text
        val lines = text.split('\n')
        val from = ((line ?: 1) - 1).coerceIn(0, lines.size)
        val to = if (limit == null) lines.size else (from + limit.coerceAtLeast(0)).coerceAtMost(lines.size)
        lines.subList(from, to).joinToString("\n")
    }

    override suspend fun write(chatId: String, cwd: String, path: String, content: String, turnKey: String, callId: String) = withContext(Dispatchers.IO) {
        if (content.length > MAX_WRITE) throw AcpException(AcpException.INVALID_PARAMS, "That's over ${MAX_WRITE / BYTES_PER_MB} MB.")
        val file = resolve(cwd, path, write = true)
        if (file.isDirectory) throw AcpException(AcpException.INVALID_PARAMS, "$path is a folder.")
        val written = try {
            WholeFileWrite.write(workspace, file, content)
        } catch (e: ToolException) {
            throw failed(e)
        } catch (e: java.io.IOException) {
            throw failed(e)
        }
        // A write that failed for good is recorded too, so the user can undo it.
        val c = written.change
        // Also when the agent was stopped meanwhile: the file has changed.
        if (c != null) withContext(NonCancellable) { recorder.record(FileChange(ChangeOwner(chatId, turnKey), callId, TOOL_NAME, c.path, c.existedBefore, c.beforeTrashId, left = c.left)) }
        written.failure?.let { throw failed(it) }
        Unit
    }

    private fun failed(e: Exception) = AcpException(AcpException.INTERNAL_ERROR, e.message ?: "The write failed.").apply { initCause(e) }

    override fun asksFirst(cwd: String, path: String): Boolean {
        val rel = relative(cwd, path) ?: return false
        val parts = rel.split('/')
        return parts.any { it in STEERING_FOLDERS } || parts.last() in STEERING_FILES
    }

    /** [path] inside the folder [cwd] maps to, as a file in the workspace; refused with an [AcpException] otherwise. */
    internal fun resolve(cwd: String, path: String, write: Boolean): File {
        val rel = relative(cwd, path)
        val parts = rel?.split('/').orEmpty()
        val refusal = when {
            rel == null -> "$path is outside the session's folder ($cwd)."
            parts.any { it == ".locus" } || (write && parts.any { it == ".git" }) -> "$path is in a folder Locus protects."
            else -> null
        }
        if (rel == null || refusal != null) throw AcpException(AcpException.INVALID_PARAMS, refusal.orEmpty())
        val folder = cwd.removePrefix(GUEST_ROOT).trim('/')
        val stored = if (folder.isEmpty()) rel else "$folder/$rel"
        return try {
            workspace.resolveStored(stored)
        } catch (e: ToolException) {
            throw AcpException(AcpException.INVALID_PARAMS, e.message.orEmpty()).apply { initCause(e) }
        }
    }

    companion object {
        /** The tool name the changes card shows for the agent's writes. */
        const val TOOL_NAME = "external_agent"
        const val GUEST_ROOT = "/workspace"
        private const val BYTES_PER_MB = 1024 * 1024
        private const val MAX_READ = 10L * BYTES_PER_MB
        private const val MAX_WRITE = 10 * BYTES_PER_MB

        /** Folders whose files run code or steer an agent: hooks, editor and agent settings. */
        private val STEERING_FOLDERS = setOf(".git", ".github", ".vscode", ".idea", ".claude", ".codex", ".gemini", ".kiro", ".opencode", ".cursor", ".husky")

        /** Files that configure agents and MCP servers. */
        private val STEERING_FILES = setOf(".mcp.json", "mcp.json", "opencode.json", "AGENTS.md", "CLAUDE.md", "GEMINI.md", ".envrc")

        /**
         * [path] relative to [cwd], or null when it isn't inside: absolute, no `.` or `..` parts, no NUL,
         * under the session's folder (which itself must be under /workspace).
         */
        fun relative(cwd: String, path: String): String? {
            val cwdOk = cwd.startsWith(GUEST_ROOT) && (cwd.length == GUEST_ROOT.length || cwd[GUEST_ROOT.length] == '/')
            val pathOk = path.startsWith("/") && !path.contains('\u0000')
            val parts = path.split('/').filter { it.isNotEmpty() }
            val base = cwd.split('/').filter { it.isNotEmpty() }
            val inside = parts.none { it == "." || it == ".." } && parts.size > base.size && parts.subList(0, base.size) == base
            return if (cwdOk && pathOk && inside) parts.drop(base.size).joinToString("/") else null
        }
    }
}
