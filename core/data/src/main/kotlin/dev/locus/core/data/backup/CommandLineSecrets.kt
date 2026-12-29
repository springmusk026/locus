package dev.locus.core.data.backup

import dev.locus.core.agent.SecretScrubber
import dev.locus.core.model.NameKind

/**
 * A local MCP server's command line (its `command` and `args`) as a backup without keys and passwords keeps it
 * (#752, #827). `command` is split into shell words ([ShellWords]); each of `args` is already one word, passed to the
 * server after `command` as it is (LocalLaunch quotes it). They're read as one run, the way the server is started, so
 * a flag at the end of `command` or of one argument takes its value from the next argument. Each word is judged once
 * ([WordSecrets]), and a word that is or holds a key is replaced, whole, by [ConnectorAddresses.REMOVED], written back
 * with balanced quotes. Then `SecretScrubber`'s patterns run over each word, each whole argument and the whole line, and
 * whatever they find goes too. What can't be read (a quote that never closes, from where it opens) goes. Everything
 * else (the program, package names, paths, ordinary options, spacing and quoting) comes back byte for byte.
 */
internal object CommandLineSecrets {
    private const val REMOVED = ConnectorAddresses.REMOVED

    /** How far `sh -c`, `$(…)` and JSON may nest before what's inside is left out whole. */
    private const val MAX_DEPTH = 6

    /** `SecretScrubber`'s credential patterns and key shapes, each find replaced by [REMOVED]. */
    private val scrubber = SecretScrubber(patternLabel = REMOVED)

    /** [line], a shell command line, cleaned. */
    fun line(line: String, depth: Int = 0): String = local(line, emptyList(), depth).first.orEmpty()

    /** [args], each one shell word, cleaned. */
    fun args(args: List<String>, depth: Int = 0): List<String> = local(null, args, depth).second

    /** One argument on its own (a JSON string, a header value), cleaned as [args] cleans each. */
    fun arg(value: String, depth: Int = 0): String = args(listOf(value), depth).single()

    /** A server's [command] and [args], cleaned as one run. */
    fun local(command: String?, args: List<String>, depth: Int = 0): Pair<String?, List<String>> {
        if (depth > MAX_DEPTH) return command?.let { REMOVED } to args.map { REMOVED }
        val run = CommandRun(depth)
        command?.let(run::command)
        args.forEach(run::arg)
        return run.finish(command != null)
    }

    /** A default already taken out (`${TOKEN:-REMOVED}`), which `SecretScrubber` would read as `TOKEN: …`. */
    private val KEPT_DEFAULT = Regex("""\$\{[A-Za-z_][A-Za-z0-9_]{0,100}+:?[-=+?]$REMOVED\}""")

    /** [text] with what `SecretScrubber` finds replaced by [REMOVED]. */
    fun strict(text: String): String = around(text, KEPT_DEFAULT, scrubber::scrub) { it }

    /** Free text (a comment, a description): each address cleaned ([ConnectorAddresses.scrub]), the rest [strict]. */
    fun freeText(text: String): String = around(text, AddressSecrets.ADDRESS, ::strict, ConnectorAddresses::scrub)

    /** [text] with each match of [pattern] through [match] and the text between them through [between]. */
    private inline fun around(text: String, pattern: Regex, between: (String) -> String, match: (String) -> String): String {
        val out = StringBuilder()
        var at = 0
        for (m in pattern.findAll(text)) {
            out.append(between(text.substring(at, m.range.first))).append(match(m.value))
            at = m.range.last + 1
        }
        return out.append(between(text.substring(at))).toString()
    }
}

/** The words of one command line and its arguments, as [CommandLineSecrets.local] reads them, in order. */
private class CommandRun(private val depth: Int) {
    private enum class Part { COMMAND, SEPARATOR, ARG }

    private class Piece(var text: String, val part: Part, val word: Boolean)

    private val words = WordSecrets(depth)
    private val inner = WordSecrets(depth, strictJson = false)
    private val pieces = mutableListOf<Piece>()
    private var expect: Expect = Expect.Word
    private var afterShell = false

    fun command(line: String) {
        var at = 0
        for (w in ShellWords.split(line)) {
            pieces += Piece(line.substring(at, w.start), Part.COMMAND, word = false)
            pieces += Piece(render(line, w), Part.COMMAND, word = true)
            at = w.end
        }
        pieces += Piece(line.substring(at), Part.COMMAND, word = false)
    }

    fun arg(value: String) {
        pieces += Piece(" ", Part.SEPARATOR, word = false)
        val (expectBefore, shellBefore) = expect to afterShell
        val whole = judge(words, value)?.first ?: value
        // One argument that holds several words: each is read too, as a command line's would be, after the whole-word pass.
        val out = if (whole.none(Char::isWhitespace)) whole else byWords(whole, expectBefore, shellBefore)
        pieces += Piece(out, Part.ARG, word = true)
    }

    /**
     * [value] read word by word from the state before it ([expectBefore], [shellBefore]), whatever the whole-word pass
     * made of it. From a `{` or `[` that starts JSON on, it is cleaned as JSON, or goes when it doesn't parse.
     */
    private fun byWords(value: String, expectBefore: Expect, shellBefore: Boolean): String {
        // A value of several words can start with its scheme (`Bearer REMOVED`), which stays.
        expect = if (expectBefore is Expect.Value && expectBefore.kind != NameKind.PLAIN) Expect.SchemeOrValue(expectBefore.kind) else expectBefore
        afterShell = shellBefore
        val start = JSON_START.find(value)?.range?.first ?: value.length
        val head = CommandLineSecrets.strict(eachWord(value.substring(0, start), ::piece))
        val tail = value.substring(start)
        val json = if (tail.isEmpty()) "" else JsonSecrets.clean(tail.trimEnd(), depth + 1)?.plus(tail.substring(tail.trimEnd().length)) ?: ConnectorAddresses.REMOVED
        return head + json
    }

    /** One word inside an argument, with the quotes at its ends kept as they are. */
    private fun piece(raw: String): String {
        val lead = raw.takeWhile { it in QUOTES }
        val core = raw.substring(lead.length).dropLastWhile { it in QUOTES }
        val trail = raw.substring(lead.length + core.length)
        return lead + (judge(inner, core)?.first ?: core) + trail
    }

    private fun render(line: String, w: ShellWord): String {
        val source = line.substring(w.start, w.end)
        return when (w.kind) {
            ShellWord.Kind.OPERATOR -> source.also {
                expect = Expect.Word
                afterShell = false
            }
            // Never run, but read as a command line too: a key pasted after `#` is still a key.
            ShellWord.Kind.COMMENT -> "#" + (if (expect.isKey()) ConnectorAddresses.REMOVED else CommandLineSecrets.freeText(CommandLineSecrets.line(w.value, depth + 1)))
            ShellWord.Kind.WORD -> if (w.broken) {
                // From an unclosed quote on, nothing can be read: it goes, and so does the part before it if that holds a key.
                val (expectBefore, shellBefore) = expect to afterShell
                val clean = judge(words, w.readable) == null && byWords(w.readable, expectBefore, shellBefore) == w.readable
                if (clean) line.substring(w.start, w.brokenAt) + ConnectorAddresses.REMOVED else ConnectorAddresses.REMOVED
            } else {
                quoted(w, source)
            }
        }
    }

    /** A whole word, and, when it holds blanks (`"srv --api-key …"`), each word in it too; the stricter result. */
    private fun quoted(w: ShellWord, source: String): String {
        val (expectBefore, shellBefore) = expect to afterShell
        val judged = judge(words, w.value)
        val whole = judged?.first ?: w.value
        val out = if (whole.none(Char::isWhitespace)) whole else byWords(whole, expectBefore, shellBefore)
        return when {
            out == w.value -> source
            out == whole && judged != null -> write(out, judged.second, w.quoting)
            else -> write(out, "", w.quoting)
        }
    }

    private fun write(value: String, kept: String, quoting: Quoting): String =
        if (kept.isNotEmpty() && ShellWords.quote(kept, Quoting.SINGLE) == kept) kept + ShellWords.quote(value.substring(kept.length), quoting)
        else ShellWords.quote(value, quoting)

    /** [value]'s new value and the part of it that stays bare, or null when it stays as it is. Moves [expect] on. */
    private fun judge(judge: WordSecrets, value: String): Pair<String, String>? {
        val nested = afterShell && SHELL_C.matches(value)
        val judged = if (nested) Judged(null, next = Expect.Nested) else judge.judge(value, expect)
        expect = judged.next
        afterShell = SHELLS.contains(value.substringAfterLast('/')) || (afterShell && !nested && value.startsWith("-"))
        val cleaned = judged.value ?: value
        // A name and a scheme waiting for their value (`AUTHORIZATION=Bearer`, `Authorization:Bearer`) hold no key themselves.
        val waiting = cleaned == value && judged.next != Expect.Word
        val out = if (waiting) cleaned else CommandLineSecrets.strict(cleaned)
        return when {
            out == value -> null
            out != cleaned -> out to ""
            else -> out to judged.kept
        }
    }

    /**
     * The cleaned command (when there was one) and arguments, after `SecretScrubber` has read the whole line: a find
     * that spans words (`client_secret = …`) takes the word where it starts.
     */
    fun finish(hasCommand: Boolean): Pair<String?, List<String>> {
        repeat(pieces.count { it.word } + 1) {
            val joined = pieces.joinToString("") { it.text }
            val scrubbed = CommandLineSecrets.strict(joined)
            if (scrubbed == joined) return result(hasCommand)
            val target = wordAt(joined.commonPrefixWith(scrubbed).length)
            if (target == null || target.text == ConnectorAddresses.REMOVED) return@repeat
            target.text = ConnectorAddresses.REMOVED
        }
        // Something that can't be placed in one word: nothing of it is kept.
        pieces.filter { it.word }.forEach { it.text = ConnectorAddresses.REMOVED }
        return result(hasCommand)
    }

    private fun wordAt(offset: Int): Piece? {
        var end = 0
        return pieces.firstOrNull { piece ->
            end += piece.text.length
            piece.word && end > offset
        }
    }

    private fun result(hasCommand: Boolean): Pair<String?, List<String>> =
        (if (hasCommand) pieces.filter { it.part == Part.COMMAND }.joinToString("") { it.text } else null) to
            pieces.filter { it.part == Part.ARG }.map { it.text }

    private companion object {
        const val QUOTES = "\"'"

        /**
         * Where JSON starts inside an argument: a `{` that starts a word, then a quote, or a `[` with a quote, a brace or
         * another list right after it. A shell's `[ "$X" = 1 ]` and `[[ … ]]` have a blank there.
         */
        val JSON_START = Regex("""(?<!\S)(?:\{(?=[ \t]{0,20}+["}])|\[(?=["{\]]|\[["{\]\[0-9]))""")
        val SHELLS = setOf("sh", "bash", "zsh", "dash", "ash", "ksh", "mksh")

        /** A shell's flags that include `-c`: the next word is a command line. */
        val SHELL_C = Regex("-[A-Za-bd-z]{0,10}+c[A-Za-z]{0,10}+")
    }
}

/** Whether a key is expected next, after a key flag or a credential's header. */
private fun Expect.isKey(): Boolean = (this is Expect.Value && kind != NameKind.PLAIN) || this is Expect.SchemeOrValue

/** [text] with each word through [piece]; a `$(…)` is one word with what it's in, blanks and all. */
private fun eachWord(text: String, piece: (String) -> String): String {
    val out = StringBuilder()
    var at = 0
    while (at < text.length) {
        var end = at
        while (end < text.length && !text[end].isWhitespace()) {
            val close = if (text.startsWith("$(", end)) ShellWords.substitutionEnd(text, end + 2) else -1
            end = if (close > 0) close else end + 1
        }
        if (end > at) out.append(piece(text.substring(at, end)))
        at = end
        while (at < text.length && text[at].isWhitespace()) out.append(text[at++])
    }
    return out.toString()
}
