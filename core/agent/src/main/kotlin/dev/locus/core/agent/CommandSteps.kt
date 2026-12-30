package dev.locus.core.agent

import dev.locus.core.agent.tools.ReadArguments
import dev.locus.core.agent.tools.ReadCommands
import dev.locus.core.model.ConnectedFolders
import dev.locus.core.model.Verification

/**
 * Reads a shell command step by step for [StaleChecks]: whether it only builds, tests and checks (so what it writes
 * is build output), whether it does something else after its check, whether it can change files at all, and which
 * top-level folder it ran in. Text work only, like [Verification]; a command it can't read counts as changing files.
 */
internal object CommandSteps {
    private val QUOTED = Regex("'[^']*'|\"(?:[^\"\\\\]|\\\\.)*\"")
    private val SEPARATOR = Regex("&&|\\|\\||;|\\||\n")
    val LEADING_ENV = Regex("^([A-Za-z_][A-Za-z0-9_]*=\\S*\\s+)+")
    val WHITESPACE = Regex("\\s+")

    /** Steps that change nothing on their own (with no redirect to a file). */
    private val HARMLESS = setOf("cd", "echo", "export", "set", "true", ":", "pwd")

    /** git commands that leave the working tree as it is. */
    private val GIT_KEEPS_FILES = setOf("add", "commit", "push", "status", "log", "diff", "show", "fetch", "tag", "remote", "rev-parse", "ls-files", "blame", "describe")

    /** Those that can write what they show to a file (`--output`), also with the option made by braces. */
    private val GIT_SHOWS = setOf("log", "diff", "show")

    /** A flag that makes a check rewrite files: `--fix`, `--write`, `--fix-type=…`. */
    private val FIXING = Regex("(?<!\\S)--(?:fix|write)(?:[=-]\\S*)?(?!\\S)")

    /**
     * A task, goal, target or script that rewrites source: Gradle's `spotlessApply`, `ktlintFormat`, `lintFix`; Maven's
     * `spotless:apply`; make's or npm's `fmt`, `format`, `fix`, `lint:fix`.
     */
    private val FIXING_WORD = Regex("(?:.*[a-z0-9])?(?:Apply|Format|Fix)|(?:.*[:-])?(?:apply|format|fmt|fix)")

    /** `fmt` and `format` only look with these (`fmt --check`). */
    private val CHECK_ONLY = Regex("(?<!\\S)--(?:check|verify)(?!\\S)")
    private val FORMAT_WORD = Regex("(?:.*[:-])?(?:format|fmt)")

    /** What a test runner is told to pick is a name, not a task: `go test -run TestFormat`, `cargo test format`. */
    private val PICKED = Regex("(?<!\\S)(?:-run|-k|-t|--tests|--filter)[= ]\\s*\\S+|(?<=^cargo test )[^-\\s]\\S*")

    /** `> file`, `>> file`, `2> file`, but not `2>&1` or `> /dev/null`. */
    private val WRITES = Regex(">>?\\s*(?!&|/dev/null(?:\\s|$))\\S")
    private val CD = Regex("^cd\\s+(\\S+)$")

    /** One step: its [text] with quoted text left out, and as [written]. */
    class Step(val text: String, val written: String)

    /** The command's steps, split at `&&`, `||`, `;`, `|` and new lines outside quotes. */
    fun split(command: String): List<Step> {
        // Quoted text covered by as many other characters, so the separators found are the shell's own.
        val covered = command.replace(QUOTED) { "\"".repeat(it.value.length) }
        val separators = SEPARATOR.findAll(covered).map { it.range }.toList()
        val starts = listOf(0) + separators.map { it.last + 1 }
        val ends = separators.map { it.first } + command.length
        return starts.zip(ends) { from, to -> command.substring(from, to).trim() }.filter { it.isNotEmpty() }
            .map { Step(it.replace(QUOTED, "''"), it) }
    }

    /** Every step is a build, test or check, or harmless, and nothing asks it to fix files: what it writes is output. */
    fun allChecks(command: String?): Boolean {
        val steps = command?.let(::split).orEmpty()
        return steps.any { isCheck(it.text) } && steps.all { isCheck(it.text) || harmless(it) } && !FIXING.containsMatchIn(command.orEmpty()) &&
            steps.none { isCheck(it.text) && fixes(it.text) }
    }

    /** A check step that also rewrites files: one of its words after the program is a [FIXING_WORD] (`make fmt test`). */
    private fun fixes(step: String): Boolean {
        val words = step.replace(LEADING_ENV, "").replace(PICKED, "").split(WHITESPACE).filter { it.isNotEmpty() }.drop(1).filterNot { it.startsWith("-") }
        val checkOnly = CHECK_ONLY.containsMatchIn(step)
        return words.any { w -> FIXING_WORD.matches(w) && !(checkOnly && FORMAT_WORD.matches(w)) }
    }

    /** Something other than a check or a harmless step comes after the command's last check (`npm test && sed -i …`). */
    fun editsAfterCheck(command: String?): Boolean {
        val steps = command?.let(::split).orEmpty()
        val last = steps.indexOfLast { isCheck(it.text) }
        return last >= 0 && steps.drop(last + 1).any { !isCheck(it.text) && !harmless(it) }
    }

    /** Whether the command can change files: not only reads, harmless steps and checks. Unknown (null) can. */
    fun changesFiles(command: String?): Boolean =
        command == null || !allChecks(command) && !split(command).all(::harmless)

    /**
     * The top-level workspace folder a command ran in, from its `cwd` (a Linux path, `/workspace/app`) and a leading
     * `cd X`: `app`, or `folders/<name>` for a connected folder. Null at the workspace root or when it can't tell.
     */
    fun folder(cwd: String?, command: String?): String? {
        val base = relative(cwd?.trim()?.ifEmpty { null } ?: "/workspace")
        val cd = command?.split(SEPARATOR)?.firstOrNull()?.trim()?.let { CD.find(it)?.groupValues?.get(1)?.trim('"', '\'') }
        val dir = when {
            base == null -> null
            cd == null -> base
            cd.startsWith("/") -> relative(cd)
            cd.startsWith("~") || cd == "-" -> null
            else -> "$base/$cd"
        }
        return dir?.let(::top)
    }

    private fun isCheck(step: String) = Verification.detect(step) != null

    /** The step only reads, or changes nothing on its own. */
    fun harmless(step: Step): Boolean {
        val words = step.text.replace(LEADING_ENV, "").split(WHITESPACE).filter { it.isNotEmpty() }
        val program = words.firstOrNull()?.substringAfterLast('/')
        return (program in HARMLESS && !WRITES.containsMatchIn(step.text)) ||
            (program == "git" && gitKeepsFiles(words.getOrNull(1), step.written)) ||
            ReadCommands.isReadOnly(step.written)
    }

    /** git's [verb] leaves the files as they are, and the step as [written] doesn't send what it shows to one. */
    private fun gitKeepsFiles(verb: String?, written: String): Boolean =
        verb in GIT_KEEPS_FILES && written.split(WHITESPACE).none { ReadArguments.gitOutput(it.trim('"', '\'')) } &&
            (verb !in GIT_SHOWS || ShellLexer(written).commands().orEmpty().none { it.braces })

    /** A Linux path as a workspace-relative one ("" for the root); null outside the workspace. */
    private fun relative(path: String): String? = when {
        path == "/workspace" -> ""
        path.startsWith("/workspace/") -> path.removePrefix("/workspace/")
        path.startsWith("/") -> null
        else -> path
    }

    /** The first folder of [dir] (`..` resolved), or null for the root or a path that climbs out. */
    private fun top(dir: String): String? {
        val parts = ArrayList<String>()
        var climbsOut = false
        dir.split('/').filter { it.isNotEmpty() && it != "." }.forEach { p ->
            if (p != "..") parts += p else if (parts.isEmpty()) climbsOut = true else parts.removeAt(parts.lastIndex)
        }
        return when {
            climbsOut || parts.isEmpty() -> null
            parts[0] == ConnectedFolders.PREFIX && parts.size > 1 -> "${parts[0]}/${parts[1]}"
            else -> parts[0]
        }
    }
}
