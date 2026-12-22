package dev.locus.core.data.backup

import dev.locus.core.agent.AuditRedactor
import dev.locus.core.agent.SecretScrubber

/**
 * A local MCP server's command line (its `command` and `args`) as a backup without keys and passwords keeps it
 * (#752). People paste keys into a command line, so each word is read the way [ConnectorAddresses] reads an
 * address, and a word that may be a key is replaced by [ConnectorAddresses.REMOVED]:
 * - `NAME=value`, `--name=value` and `-name=value` when the name is key-like (`API_KEY`, `--token`);
 * - the word after a key-like flag, with one or two dashes (`--api-key sk-…`, `-token …`);
 * - a key-like header's value: `Authorization: Bearer …`, `Authorization:Bearer …`, `X-Api-Key: …` (an auth scheme
 *   such as `Bearer` is kept, the credential after it goes);
 * - a URL's user and password, key-like query values and path parts ([ConnectorAddresses.scrub]);
 * - a word that looks like a key on its own: a known credential format, or a long run of a key's characters
 *   with a digit in it (so a long package name such as `mcp-server-kubernetes-readonly-tools` stays).
 * Quotes around a word are kept and read past. A value that is only a variable (`$API_KEY`, `${API_KEY}`) holds no
 * key and stays. Everything else (the program, package names, paths, ordinary options) is kept, with its spacing.
 */
internal object CommandLineSecrets {
    private const val REMOVED = ConnectorAddresses.REMOVED
    private const val QUOTES = "\"'"
    private val WORD = Regex("\\S+")
    private val ASSIGNMENT = Regex("^(-{0,2}[A-Za-z_][A-Za-z0-9_.-]*)=(.*)$")
    private val HEADER = Regex("^([A-Za-z][A-Za-z0-9-]*):(\\s*)(.*)$")
    private val PLACEHOLDER = Regex("^\\$(?:[A-Za-z_][A-Za-z0-9_]*|\\{[A-Za-z_][A-Za-z0-9_]*\\})$")
    private val scrubber = SecretScrubber()

    /** The word after `Authorization:` that names the kind of credential; the credential follows it. */
    private val AUTH_SCHEMES = setOf("bearer", "basic", "token", "bot")

    /** What the next word is, after the words read so far. */
    private enum class Next { WORD, VALUE, SCHEME_OR_VALUE }

    /** [line], a shell command line, with its key-like words replaced; anything else as it was. */
    fun line(line: String): String = lineFrom(line, Next.WORD).first

    /** [args], each one shell word (it may hold spaces), scrubbed as [line] scrubs a command line's words. */
    fun args(args: List<String>): List<String> {
        var next = Next.WORD
        return args.map { arg ->
            val (out, after) = when {
                // One shell word after a key flag is its value, spaces and all.
                next == Next.VALUE && arg.isNotBlank() -> (if (PLACEHOLDER.matches(arg.trim())) arg else REMOVED) to Next.WORD
                WORD.findAll(arg).count() > 1 -> lineFrom(arg, next)
                else -> token(arg, next)
            }
            next = after
            out
        }
    }

    private fun lineFrom(line: String, start: Next): Pair<String, Next> {
        var next = start
        val out = WORD.replace(line) { m -> token(m.value, next).let { (word, after) -> next = after; word } }
        return out to next
    }

    /** [raw] scrubbed, read as [next] says, and what the word after it is. Quotes around it are kept. */
    private fun token(raw: String, next: Next): Pair<String, Next> {
        val lead = raw.takeWhile { it in QUOTES }
        val rest = raw.substring(lead.length)
        val trail = rest.takeLastWhile { it in QUOTES }
        val core = rest.dropLast(trail.length)
        val (out, after) = when {
            core.isEmpty() -> core to next
            PLACEHOLDER.matches(core) -> core to Next.WORD
            next == Next.VALUE -> REMOVED to Next.WORD
            next == Next.SCHEME_OR_VALUE -> if (core.lowercase() in AUTH_SCHEMES) core to Next.VALUE else REMOVED to Next.WORD
            else -> word(core)
        }
        return lead + out + trail to after
    }

    private fun word(word: String): Pair<String, Next> {
        val assignment = ASSIGNMENT.matchEntire(word)?.takeIf { keyLike(it.groupValues[1].trimStart('-')) }
        val header = HEADER.matchEntire(word)?.takeIf { keyLike(it.groupValues[1]) }
        val longKey = ConnectorAddresses.looksLikeKey(word) && word.any(Char::isDigit)
        return when {
            assignment != null -> assignment.groupValues[1] + "=" + value(assignment.groupValues[2]) to Next.WORD
            header != null -> header(header)
            isKeyFlag(word) -> word to Next.VALUE
            "://" in word -> ConnectorAddresses.scrub(word) to Next.WORD
            longKey || scrubber.scrub(word) != word -> REMOVED to Next.WORD
            else -> word to Next.WORD
        }
    }

    /** A key-like header, `Name:` then nothing (the value is the next word), a scheme, or the value itself. */
    private fun header(m: MatchResult): Pair<String, Next> {
        val (name, spaces, rest) = m.destructured
        val scheme = rest.substringBefore(' ')
        return when {
            rest.isEmpty() -> m.value to Next.SCHEME_OR_VALUE
            rest.lowercase() in AUTH_SCHEMES -> m.value to Next.VALUE
            scheme.lowercase() in AUTH_SCHEMES -> "$name:$spaces$scheme ${value(rest.substringAfter(' ').trim())}" to Next.WORD
            else -> "$name:$spaces${value(rest)}" to Next.WORD
        }
    }

    /** A key's [value]: kept when it's only a variable, else [REMOVED]. */
    private fun value(value: String): String = if (PLACEHOLDER.matches(value)) value else REMOVED

    /** Whether [word] is a flag whose value, the next word, is a key: `--api-key`, `--token`, `-token`. */
    private fun isKeyFlag(word: String): Boolean =
        word.startsWith("-") && word.trimStart('-').length > 1 && '=' !in word && keyLike(word.trimStart('-'))

    private fun keyLike(name: String): Boolean = AuditRedactor.kindOfKey(name) != null || name.lowercase() in ConnectorAddresses.KEY_NAMES
}
