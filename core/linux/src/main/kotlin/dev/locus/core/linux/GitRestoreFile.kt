package dev.locus.core.linux

import dev.locus.core.agent.ApprovalPreview
import dev.locus.core.agent.FileDiff
import dev.locus.core.agent.ObjectSchema
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.str
import dev.locus.core.agent.tools.ChangeRecorder
import dev.locus.core.agent.tools.FileChange
import dev.locus.core.agent.tools.LeftState
import dev.locus.core.agent.tools.TrashEntry
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import dev.locus.core.model.GitTools
import dev.locus.core.model.HiddenText
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * git_restore_file: puts one file back to how it is in the last commit (HEAD), in the working tree and the
 * staging area, as `git restore --source=HEAD --staged --worktree` does; a deleted file comes back. It throws
 * work away, so it asks like git_commit, and its approval card shows the diff it would discard.
 *
 * Like the file tools, it keeps what's there now in the workspace trash first and reports the change to
 * [changes], so the chat's changes card shows it and Undo puts the file back (docs/design/change-tracking.md).
 * git runs with [GIT_PRELUDE] and the same hardening as git_commit: no hooks, no fsmonitor, and a repository
 * whose own config names a filter program is refused. A file that isn't in HEAD (new, or never committed) is
 * refused before the user is asked, as are folders and paths outside the project.
 */
internal class GitRestoreFile(
    private val linux: LinuxEnvironment,
    private val ws: Workspace,
    private val changes: ChangeRecorder?,
) : Tool {
    override val risk = ToolRisk.WRITE
    override val spec = ToolSpec(
        GitTools.RESTORE_FILE,
        "Undo the uncommitted changes to one file in a git repository in the workspace (runs git in Linux): puts it back to how it is " +
            "in the last commit (HEAD), staged changes included, and brings it back if it was deleted. What's there now goes to the trash, " +
            "and the user can undo this from the chat's changes. Use it only when the user asks to throw changes away, or to undo your own " +
            "edits to a file. A file that isn't in the last commit can't be restored.",
        ObjectSchema()
            .string("path", "The file, relative to the repository.")
            .string("repo", "The repository's folder, relative to the workspace root. Defaults to the root.", required = false)
            .build(),
    )

    override fun describe(args: JsonObject): String = describeText(args).english

    override fun describeText(args: JsonObject) = ApprovalLineText(ApprovalPhrase.GIT_RESTORE_FILE, args.str("path").orEmpty())

    /** A connected folder, a folder, or a file not in HEAD can't be restored: refused before the user is asked. */
    override suspend fun precheck(args: JsonObject): String? =
        connectedRepoProblem(ws, args.str("repo"), listOfNotNull(args.str("path"))) ?: committedProblem(args)

    /** Why git can't restore the file, from [committedCheck]; null when it can, or when that can't be told yet (execute reports it). */
    private suspend fun committedProblem(args: JsonObject): String? {
        if (linuxNotReadyMessage(linux.status.value) != null) return null
        val result = runCatching {
            val target = target(args)
            linux.run(GIT_PRELUDE + committedCheck(target.inRepo), cwd = target.cwd, timeoutMs = 30_000)
        }.getOrNull()
        return result?.takeIf { it.exitCode in REFUSALS }?.output?.trim()
    }

    /** The diff the restore would discard: the file as it is now against HEAD, from git, without changing anything. */
    override suspend fun preview(args: JsonObject): ApprovalPreview? {
        val path = args.str("path") ?: return null
        val diff = try {
            val target = withContext(Dispatchers.IO) { target(args) }
            val result = linux.run(GIT_PRELUDE + committedCheck(target.inRepo) + restoreDiffCommand(target.inRepo), cwd = target.cwd, timeoutMs = 30_000, maxChars = PREVIEW_CHARS)
            when {
                result.exitCode != 0 || result.timedOut -> FileDiff(path, FileDiff.State.UNREADABLE)
                result.truncated -> FileDiff(path, FileDiff.State.TOO_LARGE)
                else -> restoreDiff(path, result.output)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            FileDiff(path, FileDiff.State.UNREADABLE)
        }
        return ApprovalPreview(emptyList(), diff = diff)
    }

    override suspend fun execute(args: JsonObject): ToolResult {
        linuxNotReadyMessage(linux.status.value)?.let { return ToolResult.error(it) }
        val target = withContext(Dispatchers.IO) { target(args) }
        val check = linux.run(GIT_PRELUDE + committedCheck(target.inRepo), cwd = target.cwd, timeoutMs = 30_000)
        return when {
            check.timedOut -> ToolResult.error("git took too long and was stopped.\n${check.output}")
            check.exitCode != 0 -> ToolResult.error(check.output.trim().ifEmpty { "git failed (exit code ${check.exitCode})." })
            else -> restore(target)
        }
    }

    /** Keeps what's there in the trash, puts [target] back to HEAD and records the change. */
    private suspend fun restore(target: Target): ToolResult {
        val existed = target.file.exists()
        // What's there now goes to the trash first, as an overwrite by the file tools does, so Undo can put it back.
        val before = if (existed) withContext(Dispatchers.IO) { ws.backup(target.file, TrashEntry.Reason.OVERWRITTEN) } else null
        val result = linux.run(GIT_PRELUDE + restoreCommand(target.inRepo), cwd = target.cwd, timeoutMs = 60_000)
        // Hashed right after git, as close to what it wrote as can be told from here, not when the change is recorded.
        val left = if (result.exitCode == 0 && !result.timedOut) withContext(Dispatchers.IO) { LeftState.of(target.file) } else null
        return when {
            result.timedOut -> ToolResult.error("git took too long and was stopped.\n${result.output}")
            result.exitCode != 0 -> ToolResult.error("git failed (exit code ${result.exitCode}).\n${result.output.ifBlank { "(no output)" }}")
            else -> {
                record(target, existed, before?.id, left)
                val kept = if (existed) " What was there is in the trash, and the user can undo this from the chat's changes." else ""
                ToolResult("Restored ${target.inRepo} to how it is in the last commit (${if (existed) "its uncommitted changes are gone" else "it was deleted, and is back"}).$kept")
            }
        }
    }

    /** Tells change tracking about the restore; like the file tools, a failure here never fails the call. */
    private suspend fun record(target: Target, existed: Boolean, beforeTrashId: String?, left: LeftState?) {
        val ctx = currentCoroutineContext()[ToolCallContext]
        val owner = ctx?.changeOwner
        val recorder = changes
        if (ctx == null || owner == null || recorder == null) return
        try {
            recorder.record(FileChange(owner, ctx.callId, spec.name, ws.stored(target.file), existedBefore = existed, beforeTrashId = beforeTrashId, left = left))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /** The file [args] name: in the workspace (never outside it), not a folder, with its path in the repository. */
    private fun target(args: JsonObject): Target {
        val path = args.str("path")?.trim().orEmpty().ifEmpty { throw ToolException("path is required: the file to restore, relative to the repository.") }
        val repo = ws.existing(args.str("repo") ?: ".")
        val rel = ws.relative(repo)
        val file = ws.resolve(if (rel == ".") path else "$rel/$path")
        val inRepo = file.relativeTo(repo.canonicalFile).path
        when {
            !repo.isDirectory -> "'${args.str("repo")}' is a file; give the repository's folder."
            inRepo.isEmpty() || inRepo == "." -> "'$path' is the repository itself; name one file."
            file.isDirectory -> "'$path' is a folder; git_restore_file restores one file at a time."
            else -> null
        }?.let { throw ToolException(it) }
        return Target(file, inRepo, if (rel == ".") "/workspace" else "/workspace/$rel")
    }

    private class Target(val file: File, val inRepo: String, val cwd: String)

    companion object {
        /** Exit codes of [committedCheck] whose message says why the file can't be restored. */
        private val REFUSALS = setOf(NOT_A_REPO, NO_COMMITS, NOT_COMMITTED, 3, 127)

        /** git's diff output kept for the card; past this it says the file is too large to show. */
        private const val PREVIEW_CHARS = 400_000
    }
}

private const val NOT_A_REPO = 5
private const val NO_COMMITS = 6
private const val NOT_COMMITTED = 4

/** git with pathspec magic off, so a path is only ever that file (a `:(glob)` or `*` names nothing more). */
private const val GIT_LITERAL = "git -c safe.directory='*' -c core.fsmonitor=false -c core.hooksPath=/dev/null -c core.quotepath=off -c color.ui=never --no-pager --literal-pathspecs"

/**
 * The checks before a restore of [path] (relative to the repository, the command's folder): it's a git
 * repository, with a commit, in which [path] is a file. Each failure prints what to tell the user and exits
 * with its own code.
 */
internal fun committedCheck(path: String): String {
    if (path.startsWith("-")) throw ToolException("'$path' isn't a valid path.")
    val spec = shellQuote("HEAD:$path")
    return "$GIT_LITERAL rev-parse --git-dir >/dev/null 2>&1 || { echo \"This folder isn't in a git repository, so there's no commit to restore from.\"; exit $NOT_A_REPO; }; " +
        "$GIT_LITERAL rev-parse -q --verify HEAD >/dev/null 2>&1 || { echo \"The repository has no commits yet, so there's nothing to restore from.\"; exit $NO_COMMITS; }; " +
        "[ \"\$($GIT_LITERAL cat-file -t $spec 2>/dev/null)\" = blob ] || { echo ${shellQuote("$path isn't a file in the last commit (it's new, untracked or a folder), so it can't be restored. To remove a new file, use delete_path.")}; exit $NOT_COMMITTED; }; "
}

/** The diff a restore of [path] would make: the working file to HEAD, as git sees it (staged changes included). */
internal fun restoreDiffCommand(path: String): String =
    "$GIT_LITERAL diff --no-ext-diff --no-textconv --no-color -R HEAD -- ${shellQuote(path)}"

/** Puts [path] back to HEAD in the staging area and the working tree. */
internal fun restoreCommand(path: String): String =
    "$GIT_LITERAL restore --source=HEAD --staged --worktree -- ${shellQuote(path)}"

/**
 * The approval card's [FileDiff] from git's unified diff of one file ([restoreDiffCommand]'s output): the lines
 * from the first hunk on (the `diff --git`, `index`, `---` and `+++` lines before it are headers), cut and
 * cleaned of hidden characters as the edit tools' cards are.
 */
internal fun restoreDiff(path: String, output: String): FileDiff {
    val lines = output.lines().dropLastWhile { it.isEmpty() }
    val first = lines.indexOfFirst { it.startsWith("@@") }
    val header = if (first < 0) lines else lines.subList(0, first)
    return when {
        header.any { it.startsWith("Binary files ") || it.startsWith("GIT binary patch") } -> FileDiff(path, FileDiff.State.BINARY)
        first < 0 -> FileDiff(path, FileDiff.State.NO_CHANGE)
        else -> hunks(path, lines.subList(first, lines.size), newFile = header.any { it.startsWith("new file mode") })
    }
}

/** [restoreDiff]'s card from the diff's [body] (its hunks), cut to [FileDiff.MAX_LINES] lines. */
private fun hunks(path: String, body: List<String>, newFile: Boolean): FileDiff {
    val added = body.count { it.startsWith("+") }
    val removed = body.count { it.startsWith("-") }
    val shown = body.take(FileDiff.MAX_LINES)
    var hidden = 0
    val cleaned = shown.map { line ->
        val c = HiddenText.clean(line)
        hidden += c.removed
        c.text.let { if (it.length > FileDiff.MAX_LINE_CHARS) it.take(FileDiff.MAX_LINE_CHARS) + "…" else it }
    }
    val shownChanged = shown.count { it.startsWith("+") || it.startsWith("-") }
    val state = if (newFile) FileDiff.State.NEW_FILE else FileDiff.State.CHANGE
    return FileDiff(path, state, cleaned, added, removed, moreChanged = (added + removed - shownChanged).coerceAtLeast(0), hiddenChars = hidden)
}
