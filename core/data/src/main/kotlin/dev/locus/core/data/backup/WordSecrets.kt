package dev.locus.core.data.backup

/** What the next word of a command line is, after the words read so far. */
internal sealed interface Expect {
    /** A word of its own. */
    data object Word : Expect

    /** The value of a flag or header with a name of [kind] (`--api-key` then the key). */
    data class Value(val kind: NameKind) : Expect

    /** After `Authorization:`: a scheme such as `Bearer` (the key follows it), or the key itself. */
    data class SchemeOrValue(val kind: NameKind) : Expect

    /** A header, after `-H` or `--header`. */
    data object Header : Expect

    /** A user, after `-u` or `--user`: its password, after a colon, goes. */
    data object User : Expect

    /** A command line of its own, after `sh -c`. */
    data object Nested : Expect
}

/**
 * A word as cleaned: [value] is its new value (null when it stays as it is), and its first [kept] characters are
 * unchanged and can stay bare (a flag's name and `=`), so only the rest needs quotes. [next] is what the next word is.
 */
internal class Judged(val value: String?, val kept: String = "", val next: Expect = Expect.Word)

/**
 * One word of a command line, judged once (#827): a flag and its value (`--name=value`, `--name value`, `-name value`),
 * a `NAME=value` assignment, a header (`--header=`, `--header`, `-H`, `-H"Name: v"` and a bare `Name: value`), then
 * [ValueSecrets] for a value and for a word on its own (JSON, an address, a key-shaped word). [depth] counts how far
 * inside `sh -c`, `$(…)` or JSON the word is. With [strictJson] off (the words inside one argument), text that only
 * looks like JSON stays.
 */
internal class WordSecrets(private val depth: Int, strictJson: Boolean = true) {
    private val values = ValueSecrets(depth, strictJson)

    fun judge(value: String, expect: Expect): Judged = when (expect) {
        Expect.Word -> word(value)
        is Expect.Value -> if (FLAG.matches(value)) word(value) else Judged(values.under(expect.kind, value))
        is Expect.SchemeOrValue -> when {
            value.lowercase() in KeyValues.SCHEMES -> Judged(null, next = Expect.Value(NameKind.KEY))
            FLAG.matches(value) -> word(value)
            else -> Judged(values.under(expect.kind, value))
        }
        Expect.Header -> header(value)
        Expect.User -> Judged(user(value))
        Expect.Nested -> Judged(wrapped(value) { CommandLineSecrets.line(it, depth + 1) })
    }

    fun word(value: String): Judged {
        val dash = value.length > 1 && value[0] == '-'
        val oneLetter = dash && value[1] in ATTACHED
        val assignment = ASSIGNMENT.matchEntire(value)
        return when {
            value.isEmpty() || KeyValues.isPlaceholder(value) -> Judged(null)
            oneLetter -> attached(value) ?: flag(value)
            dash -> flag(value)
            assignment != null -> assignment(assignment.groupValues[1], assignment.groupValues[2])
            HEADER.matches(value) && "://" !in value -> header(value)
            else -> Judged(values.standalone(value))
        }
    }

    /** `-phunter2`, `-H"Name: value"`, `-ualice:pw`, `-eNAME=value`: a one-letter flag and its value in one word. */
    private fun attached(value: String): Judged? {
        val rest = value.substring(2)
        val prefix = value.substring(0, 2)
        val takesValue = !rest.startsWith("=")
        val judged = when (value[1]) {
            'p' -> if (takesValue && !rest.all { it.isLetter() || it == '-' }) Judged(values.under(NameKind.KEY, rest)) else null
            'H' -> if (':' in rest) header(rest) else null
            'u' -> if (takesValue && ':' in rest) Judged(user(rest)) else null
            else -> if (ASSIGNMENT.matches(rest)) word(rest) else null
        } ?: return null
        return Judged(prefix + (judged.value ?: rest), kept = prefix, next = judged.next)
    }

    /** `--name`, `--name=value`, `-name=value`. */
    private fun flag(value: String): Judged {
        val eq = value.indexOf('=')
        val bare = (if (eq > 0) value.substring(0, eq) else value).trimStart('-')
        if (eq < 0) return Judged(null, next = after(bare))
        val prefix = value.substring(0, eq + 1)
        val rest = value.substring(eq + 1)
        val kind = KeyNames.of(bare)
        val judged = when {
            isHeaderFlag(bare) -> header(rest)
            bare == "u" || bare == "user" -> Judged(user(rest))
            bare == "p" -> Judged(values.under(NameKind.KEY, rest))
            kind != NameKind.PLAIN -> Judged(values.under(kind, rest))
            else -> word(rest)
        }
        return Judged(prefix + (judged.value ?: rest), kept = prefix, next = judged.next)
    }

    /** What follows a flag with no `=`: `-H` a header, `-u` a user, `-p` and a credential's name a key. */
    private fun after(bare: String): Expect {
        val kind = KeyNames.of(bare)
        return when {
            isHeaderFlag(bare) -> Expect.Header
            bare == "u" || bare == "user" -> Expect.User
            bare == "p" -> Expect.Value(NameKind.KEY)
            kind != NameKind.PLAIN -> Expect.Value(kind)
            else -> Expect.Word
        }
    }

    private fun assignment(name: String, rest: String): Judged {
        val kind = KeyNames.of(name)
        val prefix = "$name="
        return when {
            kind == NameKind.PLAIN -> Judged(prefix + (word(rest).value ?: rest), kept = prefix)
            // `AUTHORIZATION=Bearer abc`, unquoted: the key is the next word.
            kind == NameKind.KEY && rest.lowercase() in KeyValues.SCHEMES -> Judged(null, next = Expect.Value(NameKind.KEY))
            else -> Judged(prefix + values.under(kind, rest), kept = prefix)
        }
    }

    /** A header, `Name: value` or `Name:value`. A credential's header loses its value; an auth scheme before it stays. */
    private fun header(value: String): Judged {
        val m = HEADER.matchEntire(unquoted(value).second) ?: return word(value)
        val (name, spaces, rest) = m.destructured
        val kind = KeyNames.of(name)
        return when {
            kind == NameKind.PLAIN -> Judged(word(rest).value?.let { inner -> wrapped(value) { "$name:$spaces$inner" } })
            rest.isEmpty() -> Judged(null, next = Expect.SchemeOrValue(kind))
            rest.lowercase() in KeyValues.SCHEMES -> Judged(null, next = Expect.Value(NameKind.KEY))
            else -> Judged(wrapped(value) { "$name:$spaces" + values.under(kind, rest) })
        }
    }

    /** `user:password` loses the password; a user alone is an ordinary word. */
    private fun user(value: String): String = wrapped(value) { core ->
        val colon = core.indexOf(':')
        when {
            colon < 0 -> word(core).value ?: core
            KeyValues.isPlaceholder(core.substring(colon + 1)) -> core
            else -> core.substring(0, colon + 1) + ConnectorAddresses.REMOVED
        }
    }

    companion object {
        private const val ATTACHED = "pHue"
        private val FLAG = Regex("""--?[A-Za-z][A-Za-z0-9_.-]{0,100}+(?:=[\s\S]*+)?""")
        private val ASSIGNMENT = Regex("""([A-Za-z_][A-Za-z0-9_.]{0,200}+)=([\s\S]*+)""")
        private val HEADER = Regex("""([A-Za-z][A-Za-z0-9_-]{0,100}+):([ \t]*+)([\s\S]*+)""")

        private fun isHeaderFlag(bare: String) = bare == "H" || KeyNames.words(bare).lastOrNull().let { it == "header" || it == "headers" }

        /** [value] with [clean] applied inside the quotes an argument can carry as part of its text (`"Bearer x"`). */
        inline fun wrapped(value: String, clean: (String) -> String): String {
            val (quote, core) = unquoted(value)
            return quote + clean(core) + quote
        }

        /** The quote around [value] and what's inside it, or no quote and [value]. */
        fun unquoted(value: String): Pair<String, String> {
            val q = value.firstOrNull()?.takeIf { it == '"' || it == '\'' }
            return if (q != null && value.length >= 2 && value.last() == q) q.toString() to value.substring(1, value.length - 1) else "" to value
        }
    }
}

/**
 * A value under a name ([under]) and a word on its own ([standalone]), for [WordSecrets]: under a credential's name
 * anything but a variable goes; on its own a word is read as JSON, an address, a `$(…)` or a key-shaped word.
 */
internal class ValueSecrets(private val depth: Int, private val strictJson: Boolean) {
    private val removed = ConnectorAddresses.REMOVED

    /**
     * A value under a name of [kind]: it goes, whatever its shape, unless it is empty, a variable (`$TOKEN`), a mode
     * (for an ambiguous name), a scheme then a variable (`Bearer $TOKEN`), or a `$(…)` that only reads a file or a store.
     * A scheme then a key keeps the scheme. A `${NAME:-default}` loses its default.
     */
    fun under(kind: NameKind, value: String): String = WordSecrets.wrapped(value) { core ->
        val space = core.indexOfFirst(Char::isWhitespace)
        val scheme = if (space > 0) core.substring(0, space).lowercase() else ""
        val after = if (space > 0) core.substring(space).trimStart() else ""
        val read = reader(core)
        when {
            core.isEmpty() || KeyValues.isPlaceholder(core) -> core
            kind == NameKind.AMBIGUOUS && KeyValues.isMode(core) -> core
            KeyValues.withoutDefault(core) != null -> KeyValues.withoutDefault(core).orEmpty()
            read != null -> read
            scheme in KeyValues.SCHEMES && after.isNotEmpty() ->
                core.substring(0, core.length - after.length) + (if (KeyValues.isPlaceholder(after)) after else removed)
            else -> removed
        }
    }

    /** `$(cat /run/secrets/token)`: a command that reads a key from somewhere else, its own line cleaned; else null. */
    private fun reader(core: String): String? {
        if (!core.startsWith("$(") || ShellWords.substitutionEnd(core, 2) != core.length) return null
        val inner = core.substring(2, core.length - 1)
        val first = ShellWords.split(inner).firstOrNull()?.takeIf { !it.broken }?.value?.substringAfterLast('/')
        return if (first in READERS) "$(" + CommandLineSecrets.line(inner, depth + 1) + ")" else null
    }

    /** A word judged on its own: JSON, an address, a `$(…)` (whose command is cleaned), or a word that looks like a key. */
    fun standalone(value: String): String? = WordSecrets.wrapped(value) { core ->
        val name = KeyValues.defaultsName(core)
        when {
            name != null && KeyNames.of(name) != NameKind.PLAIN -> KeyValues.withoutDefault(core) ?: removed
            looksJson(core) -> JsonSecrets.clean(core, depth + 1) ?: if (strictJson) removed else core
            "://" in core -> ConnectorAddresses.scrub(core)
            "$(" in core -> substitutions(core)
            ConnectorAddresses.looksLikeKey(core) && core.any(Char::isDigit) -> removed
            else -> core
        }
    }.takeIf { it != value }

    /** [core] with each `$(…)`'s command line cleaned; from one that never closes on, [removed]. */
    private fun substitutions(core: String): String {
        val out = StringBuilder()
        var at = 0
        while (at < core.length) {
            val open = core.indexOf("$(", at).let { if (it < 0) core.length else it }
            out.append(core, at, open)
            val end = if (open < core.length) ShellWords.substitutionEnd(core, open + 2) else core.length
            when {
                open == core.length -> at = core.length
                end < 0 -> {
                    out.append(removed)
                    at = core.length
                }
                else -> {
                    out.append("$(").append(CommandLineSecrets.line(core.substring(open + 2, end - 1), depth + 1)).append(')')
                    at = end
                }
            }
        }
        return out.toString()
    }

    private fun looksJson(core: String) = (core.startsWith("{") || core.startsWith("[")) && core !in NOT_JSON

    private companion object {
        val NOT_JSON = setOf("[", "[[", "{", "]", "}")

        /** Commands that read a key from a file or a password store, so `--token $(cat …)` holds none. */
        val READERS = setOf(
            "cat", "head", "tail", "pass", "gopass", "op", "security", "secret-tool", "gpg", "bw", "vault", "aws", "gcloud", "az",
            "printenv", "jq", "kubectl", "doppler", "sops", "keyring",
        )
    }
}
