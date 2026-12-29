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
 * the value after `=` and a short option's attached value; a `sh -c` or `eval` string is read in turn.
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
            walk(command, start, 0) { word, folder -> values(word).mapTo(this) { WorkspacePaths.resolve(folder, WorkspacePaths.expandHome(it)) } }
        }
        return found.filterTo(LinkedHashSet()) { WorkspacePaths.under(it, setOf(WorkspacePaths.WORKSPACE)) }
    }

    /** Hands [see] each word of [command] and the folder it is read from; an unreadable command's, split on spaces and quotes. */
    private fun walk(command: String, start: String, depth: Int, see: (word: String, folder: String) -> Unit) {
        val commands = runCatching { ShellLexer(command).commands() }.getOrNull() ?: return command.split(SPLIT).forEach { see(it, start) }
        var cwd = start
        commands.forEach { c ->
            val words = c.words.dropWhile { ASSIGNMENT.matches(it) || it in KEYWORDS }
            val name = words.firstOrNull()?.substringAfterLast('/')
            val args = words.drop(1)
            if (name == "cd" || name == "pushd") cwd = changeDir(cwd, args)
            ((if (name in PRINTERS) emptyList() else c.words) + c.redirects).forEach { see(it, cwd) }
            if (depth < MAX_DEPTH) inner(name, args).forEach { walk(it, cwd, depth + 1, see) }
        }
    }

    /** [readsOutside], where a failure to read counts as reading outside, as [NetworkCommand.reach] counts one as unreadable. */
    @Suppress("TooGenericExceptionCaught")
    private fun outsideOrFails(command: String, start: String): Boolean = try {
        readsOutside(command, start, 0)
    } catch (_: RuntimeException) {
        true
    } catch (_: StackOverflowError) {
        true
    }

    /** Whether [command], run in [start], reads from outside the workspace. */
    private fun readsOutside(command: String, start: String, depth: Int): Boolean {
        // Unreadable by the lexer: its words, split on spaces and quotes, checked as paths.
        val commands = ShellLexer(command).commands() ?: return command.split(SPLIT).any { WorkspacePaths.outside(it, start) }
        var cwd = start
        return commands.any { c ->
            val words = c.words.dropWhile { ASSIGNMENT.matches(it) || it in KEYWORDS }
            val name = words.firstOrNull()?.substringAfterLast('/')
            // echo and printf print their words; they read no file.
            val args = if (name in PRINTERS) emptyList() else words.drop(1)
            if (name == "cd" || name == "pushd") cwd = changeDir(cwd, args)
            WorkspacePaths.under(cwd, WorkspacePaths.OUTSIDE) || name == "git" && gitElsewhere(cwd, args) ||
                (c.words.take(c.words.size - words.size) + args).any { word -> values(word).any { WorkspacePaths.outside(it, cwd) } } ||
                c.redirects.any { WorkspacePaths.outside(it, cwd) } || depth < MAX_DEPTH && inner(name, args).any { readsOutside(it, cwd, depth + 1) }
        }
    }

    /** The folder after `cd [args]`: `cd`, `cd ~` and `cd $HOME` go home, `cd -` somewhere unknown (counted as home), a variable nowhere new. */
    private fun changeDir(cwd: String, args: List<String>): String {
        val target = args.firstOrNull { !it.startsWith("-") || it == "-" }?.let(WorkspacePaths::expandHome)
        return when {
            target == null || target == "-" || target.startsWith("~") -> WorkspacePaths.HOME
            ShellText.VAR in target || ShellText.MARK in target -> cwd
            else -> WorkspacePaths.resolve(cwd, target)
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
        in Shells.NAMES -> listOfNotNull(args.getOrNull(args.indexOf("-c") + 1).takeIf { "-c" in args })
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
    private val SPLIT = Regex("[\\s'\"]+")
}
