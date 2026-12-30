package dev.locus.core.agent

/**
 * Whether a shell command's output is the workspace's own rather than outside content, for
 * [Taint.isLocalOutput] and [RuleHooks.isLocal]: it runs in the workspace (its `cwd` is the workspace or a
 * folder in it, [ApprovalScopes.inWorkspace]), reads nothing that can hold content from outside it, and
 * doesn't positively reach the network ([NetworkCommand.isLocal]).
 *
 * Content from outside is what other apps and downloads leave on the phone and what's in the home folder:
 * a path under `/sdcard`, `/storage`, `/mnt`, `/media`, `/data`, `/root` or `/home`, a `~`, `$HOME` or `${HOME}`
 * path, a relative path whose `..` climbs out of `/workspace`, and any command after a `cd` (or `pushd`) to one
 * of those, or `cd` alone or `cd -`. git run in another folder (`git -C /tmp/x log`, or after `cd /tmp/x`) counts
 * too: that repository's commits, hooks and settings aren't the workspace's. The workspace's own absolute paths,
 * system folders (`/usr`, `/etc`, `/tmp`, `/dev/null`) and text that isn't a path (`sed -n '/^fun /p'`, `grep
 * "/api/v1"`, `git commit -m "Fix /login"`) don't count. Whole words are read, as [ShellLexer] gives them, with
 * the value after `=` and a short option's attached value; a `sh -c` or `eval` string is read in turn. Folders are
 * followed as [ShellFolders] does; where it can't tell, each folder it names counts.
 *
 * Not seen: a `cd` to a variable other than `$HOME`, a symbolic link made earlier into such a folder, and a
 * path an interpreter's code opens (`python3 -c 'open("/sdcard/x")'`).
 */
internal object LocalOutput {
    fun isLocal(command: String, cwd: String?): Boolean {
        val start = when {
            cwd.isNullOrBlank() -> WorkspacePaths.WORKSPACE
            !ApprovalScopes.inWorkspace(cwd) -> null
            cwd.startsWith("/") -> WorkspacePaths.normal(cwd)
            else -> WorkspacePaths.normal("${WorkspacePaths.WORKSPACE}/$cwd")
        }
        return start != null && !outsideOrFails(command, start) && NetworkCommand.isLocal(command)
    }

    /**
     * The paths [command], run in [cwd], names in the workspace (absolute, below [WorkspacePaths.WORKSPACE]): its words, their
     * values and its redirects, each read from the folder its command runs in. Only what the text says: not what a
     * pattern, a variable or a program finds.
     */
    fun named(command: String, cwd: String?): Set<String> {
        val start = WorkspacePaths.resolve(WorkspacePaths.WORKSPACE, cwd.orEmpty())
        val found = buildSet {
            walk(command, setOf(start), 0) { word, folder -> values(word).mapTo(this) { WorkspacePaths.resolve(folder, WorkspacePaths.expandHome(it)) } }
        }
        return found.filterTo(LinkedHashSet()) { WorkspacePaths.under(it, setOf(WorkspacePaths.WORKSPACE)) }
    }

    /** Hands [see] each word of [command] and each folder it is read from; an unreadable command's, split on spaces and quotes. */
    private fun walk(command: String, start: Set<String>, depth: Int, see: (word: String, folder: String) -> Unit) {
        val commands = runCatching { ShellLexer(command).commands() }.getOrNull() ?: return command.split(SPLIT).forEach { word -> start.forEach { see(word, it) } }
        anyIn(commands, start) { c, folders ->
            val words = c.words.dropWhile { ASSIGNMENT.matches(it) || it in KEYWORDS }
            val name = words.firstOrNull()?.substringAfterLast('/')
            val args = words.drop(1)
            val at = folders.at(c, name, args)
            ((if (name in PRINTERS) emptyList() else c.words) + c.redirects).forEach { word -> at.forEach { see(word, it) } }
            if (depth < MAX_DEPTH) inner(name, args).forEach { walk(it, at, depth + 1, see) }
            false
        }
    }

    /**
     * Whether [check] holds for one of [commands], each with the folders the ones before it leave. A loop goes round again, and a
     * function may run later: such a line's commands are checked once more, from every folder it was in.
     */
    private fun anyIn(commands: List<SimpleCommand>, start: Set<String>, check: (SimpleCommand, ShellFolders) -> Boolean): Boolean {
        val folders = ShellFolders(start)
        return commands.any { check(it, folders) } ||
            folders.been != start && commands.any { c -> c.words.any { it in REPEATED } } && ShellFolders(folders.been).let { again -> commands.any { check(it, again) } }
    }

    /** [readsOutside], where a failure to read counts as reading outside, as [NetworkCommand.reach] counts one as unreadable. */
    @Suppress("TooGenericExceptionCaught")
    private fun outsideOrFails(command: String, start: String): Boolean = try {
        readsOutside(command, setOf(start), 0)
    } catch (_: RuntimeException) {
        true
    } catch (_: StackOverflowError) {
        true
    }

    /** Whether [command], run in one of [start], reads from outside the workspace. */
    private fun readsOutside(command: String, start: Set<String>, depth: Int): Boolean {
        // Unreadable by the lexer: its words, split on spaces and quotes, checked as paths.
        val commands = ShellLexer(command).commands() ?: return command.split(SPLIT).any { word -> start.any { WorkspacePaths.outside(word, it) } }
        return anyIn(commands, start) { c, folders ->
            val words = c.words.dropWhile { ASSIGNMENT.matches(it) || it in KEYWORDS }
            val name = words.firstOrNull()?.substringAfterLast('/')
            // echo and printf print their words; they read no file.
            val args = if (name in PRINTERS) emptyList() else words.drop(1)
            val at = folders.at(c, name, args)
            val read = (c.words.take(c.words.size - words.size) + args).flatMap(::values) + c.redirects
            at.any { cwd -> WorkspacePaths.under(cwd, WorkspacePaths.OUTSIDE) || name == "git" && gitElsewhere(cwd, args) || read.any { WorkspacePaths.outside(it, cwd) } } ||
                depth < MAX_DEPTH && inner(name, args).any { readsOutside(it, at, depth + 1) }
        }
    }

    /** `git -C x`, `--git-dir=x`, `--work-tree=x` or the folder it runs in, outside the workspace. */
    private fun gitElsewhere(cwd: String, args: List<String>): Boolean {
        val dirs = args.withIndex().mapNotNull { (i, a) ->
            when {
                a == "-C" || a == "--git-dir" || a == "--work-tree" -> args.getOrNull(i + 1)
                a.startsWith("--git-dir=") || a.startsWith("--work-tree=") -> a.substringAfter('=')
                else -> null
            }
        }
        val inside = { path: String -> WorkspacePaths.under(path, setOf(WorkspacePaths.WORKSPACE)) }
        return !inside(cwd) || dirs.any { d -> ShellText.VAR !in d && !inside(WorkspacePaths.resolve(cwd, WorkspacePaths.expandHome(d))) }
    }

    /** A `sh -c` string and `eval`'s words: command lines read in turn. */
    private fun inner(name: String?, args: List<String>): List<String> = when (name) {
        "eval" -> listOf(args.joinToString(" "))
        in Shells.NAMES -> listOfNotNull(Shells.command(args))
        else -> emptyList()
    }

    /** [word] and the values it carries: after `=` (`--file=/sdcard/x`), and a short option's attached one (`-I/usr/include`). */
    private fun values(word: String): List<String> = listOfNotNull(
        word,
        word.substringAfter('=').takeIf { '=' in word },
        word.drop(2).takeIf { word.length > 2 && word[0] == '-' && word[1] != '-' },
    )

    private val PRINTERS = setOf("echo", "printf")

    private const val MAX_DEPTH = 4

    private val ASSIGNMENT = Regex("[A-Za-z_][A-Za-z0-9_]*\\+?=.*", RegexOption.DOT_MATCHES_ALL)
    private val KEYWORDS = setOf("!", "{", "}", "if", "then", "else", "elif", "while", "until", "do", "time")
    private val REPEATED = setOf("for", "while", "until", "select", "function")
    private val SPLIT = Regex("[\\s'\"]+")
}
