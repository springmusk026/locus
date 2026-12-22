package dev.locus.feature.chat

/**
 * A coding agent's paths as speech (docs/design/voice-mode.md, "Coding-agent chats"): `feature/chat/src/Foo.kt:12` is
 * said "Foo.kt". A word is a path when it starts with `/`, `./`, `../` or `~/`, has two or more slashes, or has one
 * whose last part has an extension that starts with a letter; a line and column after it (`:12`, `:12:3`) go. Words
 * that only look like one stay as they are: "and/or", "24/7", "km/h", dates (`1/2/2025`), web addresses and
 * `host.com/page`. Word by word, without backtracking patterns, so a long reply can't stall it. Pure, so it is tested.
 */
internal object SpeechPaths {

    /** [text] with each path said as its file (or folder) name. */
    fun shorten(text: String): String = WORD.replace(text) { m -> word(m.value, link = null) }

    /**
     * A coding agent's words as said: every address ([isAddress]: any `scheme://…`, `git@host:path`, `www.…`) as
     * [link], then each path as its file name.
     */
    fun forSpeech(text: String, link: String): String = WORD.replace(text) { m -> word(m.value, link) }

    /** One whitespace-free word: [link] for an address, its path's last part, the punctuation around it kept; anything else as it is. */
    private fun word(token: String, link: String?): String {
        val lead = token.takeWhile { it in LEADING }
        val rest = token.drop(lead.length)
        val trail = rest.takeLastWhile { it in TRAILING }
        val core = rest.dropLast(trail.length)
        if (link != null && isAddress(core)) return lead + link + trail
        val bare = withoutLine(core)
        return name(bare, lined = bare.length < core.length)?.let { lead + it + trail } ?: token
    }

    /** `ssh://host/a`, `file:///x`, `git@github.com:me/repo.git`, `www.example.com/x`: an address, not words. */
    internal fun isAddress(core: String): Boolean {
        val scheme = core.indexOf("://")
        val schemed = scheme > 0 && core[0].isLetter() && core.substring(0, scheme).all { it.isLetterOrDigit() || it in "+.-" }
        val git = core.startsWith(GIT_AT) && core.indexOf(':') > GIT_AT.length
        val www = core.startsWith(WWW, ignoreCase = true) && core.length > WWW.length
        return schemed || git || www
    }

    /** [path]'s name when it is a path, else null; [lined]: a line number came off it (`Foo.kt:12` alone is one too). */
    private fun name(path: String, lined: Boolean): String? {
        val prefixed = PREFIXES.any { path.startsWith(it) }
        val segments = path.split('/')
        val last = segments.lastOrNull { it.isNotEmpty() }
        val slashes = segments.size - 1
        val isPath = when {
            last == null || "://" in path -> false
            slashes == 0 -> lined && hasExtension(last)
            // `github.com/a/b`, `1/2/2025`: an address or a date, not a file.
            !prefixed && ('.' in segments.first() || segments.all { s -> s.all(Char::isDigit) }) -> false
            else -> prefixed || slashes >= 2 || hasExtension(segments.last())
        }
        return last.takeIf { isPath }
    }

    /** `Foo.kt`, `notes.md`, `.gitignore`-like names don't count: an extension of letters and digits, a letter first. */
    private fun hasExtension(segment: String): Boolean {
        val dot = segment.lastIndexOf('.')
        if (dot <= 0 || dot == segment.lastIndex) return false
        val ext = segment.substring(dot + 1)
        return ext.length <= MAX_EXTENSION && ext.first().isLetter() && ext.all { it.isLetterOrDigit() }
    }

    /** [path] without a trailing `:line` or `:line:column`. */
    private fun withoutLine(path: String): String {
        var end = path.length
        repeat(2) {
            val colon = path.lastIndexOf(':', end - 1)
            if (colon > 0 && colon < end - 1 && path.substring(colon + 1, end).all(Char::isDigit)) end = colon
        }
        return path.substring(0, end)
    }

    private val WORD = Regex("\\S+")
    private const val GIT_AT = "git@"
    private const val WWW = "www."
    private val PREFIXES = listOf("/", "./", "../", "~/")
    private const val LEADING = "(\"'“‘«["
    private const val TRAILING = ")\"'”’»].,;:!?…"
    private const val MAX_EXTENSION = 10
}
