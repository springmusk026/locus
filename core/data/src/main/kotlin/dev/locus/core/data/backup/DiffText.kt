package dev.locus.core.data.backup

import dev.locus.core.agent.SecretScrubber

/**
 * A changes card's unified diff (`file_changes.diff`) as a backup without keys keeps it (#847). The card reads it line by
 * line (`diffSheetLines`), so its lines stay where they are: each line's text after its `+`, `-` or space is cleaned on
 * its own, and the lines of a private key block, which no line shows as a key alone, each become `[secret]`.
 */
internal object DiffText {
    private val MARKS = setOf('+', '-', ' ')
    private val BEGIN = Regex("""-----BEGIN [A-Z ]{0,40}PRIVATE KEY-----""")
    private val END = Regex("""-----END [A-Z ]{0,40}PRIVATE KEY-----""")

    /** What a key block's lines between BEGIN and END hold: base64, or a header such as `DEK-Info:`. */
    private val PEM_BODY = Regex("""[ \t]*+(?:[A-Za-z0-9+/=]++|[A-Za-z][A-Za-z-]{0,40}+:[^\r\n]*+)?[ \t\r]*+""")

    fun clean(diff: String, t: BackupText): String {
        if (!t.mayHold(diff)) return diff
        var inKey = false
        val out = diff.split('\n').joinToString("\n") { line ->
            val mark = line.firstOrNull()?.takeIf { it in MARKS }?.toString().orEmpty()
            val body = line.substring(mark.length)
            if (inKey && !END.containsMatchIn(body) && !PEM_BODY.matches(body)) inKey = false
            when {
                inKey || (BEGIN.containsMatchIn(body) && !END.containsMatchIn(body)) -> {
                    inKey = !END.containsMatchIn(body)
                    mark + SecretScrubber.SECRET
                }
                else -> mark + t.scrub(body)
            }
        }
        return if (out == diff) diff else out
    }
}
