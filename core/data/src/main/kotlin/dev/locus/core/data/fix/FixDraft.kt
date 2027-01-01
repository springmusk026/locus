package dev.locus.core.data.fix

import dev.locus.core.agent.DraftLogs
import dev.locus.core.agent.SecretScrubber
import dev.locus.core.model.FixRequest

/**
 * The draft "Fix with …" puts in a new chat's box (docs/design/fix-with-agent.md): what failed, the command, its exit
 * code, the end of its output, a few facts about the phone's Linux, and the ask. Only ever a draft: the user reads
 * it, edits it and sends it, or doesn't.
 *
 * Every piece taken from the failure is first cleaned ([clean]: colours and other escapes out, so a coloured token
 * reads as one word), then [scrub]bed and its flag values masked ([maskFlags]), and only then cut, so a credential is
 * replaced whole rather than half of it surviving the cut. File contents never go in; only the output the screen
 * already showed.
 */
object FixDraft {
    /** Lines of output kept: the end, where the error is. */
    const val MAX_LINES = 60

    /** Characters of output kept, whatever the line count. */
    const val MAX_CHARS = 4_000

    /** A command longer than this is cut (an install script): its first lines say what it was. */
    const val MAX_COMMAND_CHARS = 600

    /** The words around the facts, in the app's language; English by default. */
    data class Words(
        val intro: String = "Something failed in Locus's Linux on my phone.",
        val what: String = "What failed",
        val command: String = "Command",
        val exitCode: String = "Exit code",
        val output: String = "Last lines of output",
        val noOutput: String = "It printed nothing.",
        val environment: String = "Environment",
        val packages: String = "Installing",
        val ask: String = "Please find out why it failed and fix it. Tell me what you'll change before you change it, " +
            "and ask before you delete or reinstall anything.",
        val withheld: String = "Its output was left out: Locus's saved keys couldn't be read, so secrets in it couldn't be removed.",
    )

    /** What the draft says about where it ran. Null parts are left out. */
    data class Env(
        val alpine: String? = null,
        val arch: String? = null,
        val android: String? = null,
        val locus: String? = null,
        /** The agent's packages being installed, with their versions ("@openai/codex@0.70.0"). */
        val agentPackages: List<String> = emptyList(),
    )

    /** [withheld]: the output was left out on purpose (see [Words.withheld]). */
    fun build(request: FixRequest, env: Env, scrub: (String) -> String, words: Words = Words(), withheld: Boolean = false): String = buildString {
        val safe: (String) -> String = { maskFlags(scrub(clean(it))) }
        appendLine(words.intro)
        appendLine()
        appendLine("${words.what}: ${oneLine(safe(request.what))}")
        request.command?.takeIf { it.isNotBlank() }?.let { cmd ->
            val shown = command(safe(cmd))
            if ('\n' in shown) {
                appendLine("${words.command}:")
                appendLine(fenced(shown, "sh"))
            } else {
                appendLine("${words.command}: ${inlineCode(shown)}")
            }
        }
        request.exitCode?.let { appendLine("${words.exitCode}: $it") }
        appendLine()
        val output = cut(safe(request.log))
        if (withheld) {
            appendLine(words.withheld)
        } else if (output.isEmpty()) {
            appendLine("${words.output}: ${words.noOutput}")
        } else {
            appendLine("${words.output}:")
            appendLine(fenced(output, DraftLogs.OUTPUT))
        }
        val facts = listOfNotNull(
            env.alpine?.let { "Alpine Linux $it" + (env.arch?.let { a -> " ($a, proot)" } ?: " (proot)") },
            env.android?.let { "Android $it" },
            env.locus?.let { "Locus $it" },
            env.agentPackages.takeIf { it.isNotEmpty() }?.let { "${words.packages}: ${it.joinToString(", ") { p -> safe(p) }}" },
        )
        if (facts.isNotEmpty()) {
            appendLine()
            appendLine("${words.environment}:")
            facts.forEach { appendLine("- $it") }
        }
        appendLine()
        append(words.ask)
    }

    /** The end of [log] as [clean] leaves it, then [cut]. */
    fun tail(log: String): String = cut(clean(log))

    /**
     * [text] as a terminal would have left it: colours and other escapes gone, carriage-return rewrites at their last
     * state, trailing spaces and blank edges dropped.
     */
    fun clean(text: String): String = text.replace(ESCAPES, "").replace("\r\n", "\n").split('\n')
        .map { it.substringAfterLast('\r').trimEnd() }
        .dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
        .joinToString("\n")

    /**
     * The last [MAX_LINES] lines of [text] within [MAX_CHARS], cut at a line, with "…" first when something was left
     * out. A single line longer than that keeps its end.
     */
    fun cut(text: String): String {
        if (text.isEmpty()) return ""
        val lines = text.split('\n')
        var kept = lines.takeLast(MAX_LINES)
        var cut = kept.size < lines.size
        while (kept.size > 1 && kept.sumOf { it.length + 1 } > MAX_CHARS) {
            kept = kept.drop(1)
            cut = true
        }
        val joined = kept.joinToString("\n").let { if (it.length > MAX_CHARS) it.takeLast(MAX_CHARS).also { cut = true } else it }
        return if (cut) "…\n$joined" else joined
    }

    /**
     * Values after a credential-named flag (`--api-key abc`, `--token=abc`, `-auth abc`) or assignment (`GH_TOKEN=abc`,
     * `db_password = abc`) masked: the forms [SecretScrubber]'s labels don't cover, a value after a space and names such
     * as `token` or `passwd`. Words in prose ("invalid token provided") are left alone.
     */
    fun maskFlags(text: String): String = listOf(DASH_FLAG, ASSIGNMENT).fold(text) { acc, r ->
        r.replace(acc) { m -> m.destructured.let { (name, between, quote) -> name + between + quote + SecretScrubber.SECRET } }
    }

    private fun command(cmd: String): String {
        val text = cmd.trim().replace("\r\n", "\n")
        return if (text.length > MAX_COMMAND_CHARS) text.take(MAX_COMMAND_CHARS).substringBeforeLast('\n', text.take(MAX_COMMAND_CHARS)) + "\n…" else text
    }

    private fun oneLine(s: String) = s.trim().lineSequence().map(String::trim).filter(String::isNotEmpty).joinToString(" ")

    /** In a fence longer than any backtick run in [text], so the block can't end early. */
    private fun fenced(text: String, lang: String): String {
        val fence = "`".repeat(maxOf(3, longestRun(text) + 1))
        return "$fence$lang\n$text\n$fence"
    }

    private fun inlineCode(text: String): String {
        val ticks = "`".repeat(longestRun(text) + 1)
        val pad = if (text.startsWith('`') || text.endsWith('`')) " " else ""
        return "$ticks$pad$text$pad$ticks"
    }

    private fun longestRun(text: String) = Regex("`+").findAll(text).maxOfOrNull { it.value.length } ?: 0

    /** A dash flag named like a credential, `=` or spaces, an optional quote, then the value (not one already masked). */
    private val DASH_FLAG = Regex(
        """(?i)((?<![\w-])--?[\w-]*(?:api[_-]?key|token|secret|password|passwd|auth)[\w-]*)(\s*=\s*|\s+)(["']?)(?!\[secret)[^\s"']{4,}""",
    )

    /** A name like a credential, `=`, an optional quote, then the value. */
    private val ASSIGNMENT = Regex(
        """(?i)(\b[\w-]*(?:api[_-]?key|token|secret|password|passwd)[\w-]*)(\s*=\s*)(["']?)(?!\[secret)[^\s"'&;,]{4,}""",
    )

    /** CSI (colours, cursor moves) and OSC sequences, and lone two-byte escapes, as [dev.locus.core.data.acp.InstallLog] strips them. */
    private val ESCAPES = Regex("""\u001B\[[0-?]*[ -/]*[@-~]|\u001B\][^\u0007\u001B]*(?:\u0007|\u001B\\)|\u001B[@-Z\\-_]""")
}
