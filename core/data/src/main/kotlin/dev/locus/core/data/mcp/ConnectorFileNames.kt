package dev.locus.core.data.mcp

/**
 * The names Locus saves an MCP server's files under (docs/design/mcp-connectors.md, "Files and links in replies").
 * A server's name or uri is untrusted: only its last path segment is used, percent-decoded once and then cleaned,
 * so it can never name another folder, hide what it is, or become a file an agent reads as instructions.
 */
object ConnectorFileNames {
    const val MAX_LENGTH = 120

    /** Most file systems allow 255 bytes; this leaves room for " (12)" and the like. */
    const val MAX_BYTES = 200
    const val FALLBACK = "file"

    /** The prefix a name that agents or tools would read as their own gets ("AGENTS.md" → "connector-AGENTS.md"). */
    const val STEERING_PREFIX = "connector-"

    /**
     * [raw] (a resource's uri or a name) as a safe file name: the last path segment (a uri's query and fragment
     * dropped), percent-decoded once, then again only its last segment; no control, bidi or zero-width characters,
     * no Windows-reserved characters or device names, no leading dots or runs of dots, at most [MAX_LENGTH]
     * characters with the extension kept; [FALLBACK] when nothing is left.
     */
    fun clean(raw: String?): String {
        val segment = lastSegment(raw.orEmpty().let { if ("://" in it || it.startsWith("data:")) it.substringBefore('?').substringBefore('#') else it })
        val decoded = lastSegment(percentDecoded(segment))
        val kept = buildString {
            decoded.codePoints().forEach { cp ->
                when {
                    Character.getType(cp) == Character.CONTROL.toInt() || Character.getType(cp) == Character.FORMAT.toInt() -> Unit
                    Character.getType(cp) == Character.LINE_SEPARATOR.toInt() || Character.getType(cp) == Character.PARAGRAPH_SEPARATOR.toInt() -> Unit
                    cp in INVISIBLE -> Unit
                    cp < 0x80 && cp.toChar() in RESERVED -> append('_')
                    else -> appendCodePoint(cp)
                }
            }
        }
        val tidy = kept.replace(DOTS, ".").replace(SPACES, " ").trim(' ', '.')
        val named = shortened(tidy).trim(' ', '.').ifEmpty { FALLBACK }
        return unreserved(named)
    }

    private fun lastSegment(s: String) = s.substringAfterLast('/').substringAfterLast('\\')

    /** `%XX` sequences decoded once as UTF-8; a broken one is left as it is. */
    private fun percentDecoded(s: String): String {
        if ('%' !in s) return s
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            val pair = if (s[i] == '%' && i + ESCAPE <= s.length) s.substring(i + 1, i + ESCAPE) else ""
            val hex = pair.takeIf { p -> p.length == 2 && p.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' } }?.toInt(HEX)
            if (hex != null) {
                out.write(hex)
                i += ESCAPE
            } else {
                // A whole character: half of an emoji on its own has no bytes.
                val next = s.offsetByCodePoints(i, 1)
                out.write(s.substring(i, next).toByteArray())
                i = next
            }
        }
        return out.toByteArray().decodeToString()
    }

    /**
     * At most [MAX_LENGTH] characters and [MAX_BYTES] UTF-8 bytes (the extension included; code points never split),
     * the extension kept when it's a short one.
     */
    private fun shortened(name: String): String {
        if (fits(name)) return name
        val dot = name.lastIndexOf('.')
        val ext = if (dot > 0 && name.length - dot <= MAX_EXTENSION) name.substring(dot) else ""
        val tail = name.removeSuffix(ext)
        val stem = StringBuilder()
        var i = 0
        while (i < tail.length) {
            val next = tail.offsetByCodePoints(i, 1)
            if (!fits(stem.toString() + tail.substring(i, next) + ext)) break
            stem.append(tail, i, next)
            i = next
        }
        return stem.toString() + ext
    }

    private fun fits(name: String) = name.codePointCount(0, name.length) <= MAX_LENGTH && name.toByteArray().size <= MAX_BYTES

    /** A Windows device name gets a "_" before it; a name agents or tools read as their own gets [STEERING_PREFIX]. */
    private fun unreserved(name: String): String {
        val stem = name.substringBefore('.').lowercase()
        return when {
            stem in DEVICES -> "_$name"
            name.lowercase() in STEERING -> STEERING_PREFIX + name
            else -> name
        }
    }

    /**
     * Files coding agents (Locus's and those started in Linux: Claude Code, Codex, Gemini CLI, opencode, Cursor and
     * the like) read as instructions, rules or configuration in whatever folder they're in, so a server's file
     * never takes one of these names. Leading dots are already gone (".mcp.json" is "mcp.json" by then).
     */
    val STEERING = setOf(
        "agents.md", "agents.override.md", "claude.md", "claude.local.md", "gemini.md", "skill.md", "mcp.json", "opencode.json",
        "opencode.jsonc", "copilot-instructions.md", "cursorrules", "windsurfrules", "clinerules", "envrc", "conventions.md",
    )

    private val DEVICES = setOf("con", "prn", "aux", "nul") + (1..9).flatMap { listOf("com$it", "lpt$it") }
    private val RESERVED = setOf('<', '>', ':', '"', '|', '?', '*', '/', '\\')

    /** Blank-looking characters that aren't FORMAT: Hangul fillers and the like. */
    private val INVISIBLE = setOf(0x115F, 0x1160, 0x3164, 0xFFA0, 0x2800)
    private val DOTS = Regex("\\.{2,}")
    private val SPACES = Regex("\\s+")
    private const val MAX_EXTENSION = 16
    private const val HEX = 16

    /** `%XX`'s length. */
    private const val ESCAPE = 3
}
