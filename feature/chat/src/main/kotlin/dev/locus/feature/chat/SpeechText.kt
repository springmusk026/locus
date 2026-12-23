package dev.locus.feature.chat

import android.content.res.Resources

/**
 * The words [SpeechText] puts in place of what can't be read aloud, in the app's language
 * (docs/design/localization.md). The defaults are the English the tests compare; [speechWords] builds
 * them from the module's strings.
 */
internal data class SpeechWords(
    val code: String = SpeechText.CODE,
    val table: String = SpeechText.TABLE,
    val link: String = SpeechText.LINK,
    val moreOnScreen: String = SpeechText.MORE_ON_SCREEN,
    val nothingToRead: String = SpeechText.NOTHING_TO_READ,
    /** What a credential becomes ([SpeechSecrets]): never read aloud. */
    val secret: String = SpeechText.SECRET,
)

/** [SpeechWords] in the language of [resources]. */
internal fun speechWords(resources: Resources) = SpeechWords(
    code = resources.getString(R.string.chat_speech_code),
    table = resources.getString(R.string.chat_speech_table),
    link = resources.getString(R.string.chat_speech_link),
    moreOnScreen = resources.getString(R.string.chat_speech_more_on_screen),
    nothingToRead = resources.getString(R.string.chat_speech_nothing_to_read),
    secret = resources.getString(R.string.agent_voice_secret),
)

/**
 * A reply as voice mode says it ([SpeechText.forAgentVoice]): [text], and whether code, tables or diffs were left out
 * ([dropped]), nothing was left to read ([empty]), or it was cut short ([cut]).
 */
internal data class AgentSpeech(val text: String, val dropped: Boolean = false, val empty: Boolean = false, val cut: Boolean = false)

/**
 * Turns a reply's Markdown into what a voice should say: no syntax, "Code block." for code, "Table."
 * for tables, link text instead of URLs, and no thinking. Pure, so it is unit tested; [ReadAloud] speaks it.
 */
internal object SpeechText {

    const val CODE = "Code block."
    const val TABLE = "Table."
    const val LINK = "link"
    const val SECRET = "a secret"

    fun prepare(markdown: String, words: SpeechWords = SpeechWords()): String {
        val text = markdown.replace(THINK, " ")
        val out = mutableListOf<String>()
        val lines = text.lines()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            val fence = FENCE.matchEntire(trimmed)
            when {
                fence != null -> {
                    // Skip to the closing fence of the same kind (or the end: an unclosed block is still code).
                    val marker = fence.groupValues[1]
                    i++
                    while (i < lines.size && !lines[i].trim().startsWith(marker)) i++
                    out += words.code
                }
                trimmed.startsWith("|") || (trimmed.contains('|') && i + 1 < lines.size && TABLE_RULE.matches(lines[i + 1].trim())) -> {
                    while (i + 1 < lines.size && lines[i + 1].trim().let { it.startsWith("|") || (it.contains('|') && it.isNotBlank()) }) i++
                    out += words.table
                }
                RULE.matches(trimmed) || trimmed.isEmpty() -> out += ""
                else -> inline(blockPrefix(trimmed), words.link).takeIf { it.isNotBlank() }?.let { out += sentence(it) }
            }
            i++
        }
        return out.joinToString("\n").replace(BLANKS, "\n\n").trim()
    }

    /** Said after a reply cut short in voice mode. */
    const val MORE_ON_SCREEN = "The rest is on the screen."

    /** Said for a reply with nothing to read aloud (only code or tables). */
    const val NOTHING_TO_READ = "Done. The answer is on the screen."

    /**
     * A reply as voice mode says it: [prepare]d, with the bare "Code block." and "Table." markers
     * dropped (in a conversation they are noise; the screen shows them), and cut at a sentence end
     * near [max] characters with [MORE_ON_SCREEN] after it, so a long report isn't read for minutes.
     */
    fun forVoice(markdown: String, max: Int = VOICE_MAX, speech: SpeechWords = SpeechWords()): String =
        voiceLines(prepare(markdown, speech).lines(), max, speech).text

    /**
     * A coding agent's reply as voice mode says it: [forVoice], with every address said as "link" and each path as
     * its file name ([SpeechPaths.forSpeech]), and whether code, tables or diffs were left out ([AgentSpeech.dropped]), so a sentence after
     * it can say they're on the screen.
     */
    fun forAgentVoice(markdown: String, max: Int = VOICE_MAX, speech: SpeechWords = SpeechWords()): AgentSpeech {
        val lines = prepare(markdown, speech).lines()
        val dropped = lines.any { it.trim() == speech.code || it.trim() == speech.table }
        return voiceLines(lines.map { SpeechPaths.forSpeech(it, speech.link) }, max, speech).copy(dropped = dropped)
    }

    /** [lines] without the bare code and table markers, cut near [max] characters ([forVoice]). */
    private fun voiceLines(lines: List<String>, max: Int, speech: SpeechWords): AgentSpeech {
        val spoken = lines.filterNot { it.trim() == speech.code || it.trim() == speech.table }
            .joinToString("\n").replace(BLANKS, "\n\n").trim()
        val text = when {
            spoken.isEmpty() -> speech.nothingToRead
            spoken.length <= max -> spoken
            else -> {
                val head = spoken.take(max)
                val end = SENTENCE_STOP.findAll(head).lastOrNull()?.range?.last?.takeIf { it >= max / 3 }
                val cut = if (end != null) head.substring(0, end + 1) else head.substringBeforeLast(' ').trimEnd(',', ';', ':') + "…"
                "${cut.trim()} ${speech.moreOnScreen}"
            }
        }
        return AgentSpeech(text, dropped = false, empty = spoken.isEmpty(), cut = spoken.length > max)
    }

    /** About a minute of speech at normal speed. */
    const val VOICE_MAX = 900

    /**
     * Splits [text] into pieces no longer than [max] characters, breaking between paragraphs, then
     * sentences, then words, and only mid-word when a single word is longer than [max].
     */
    fun chunks(text: String, max: Int): List<String> {
        require(max > 0)
        val pieces = text.split(PARAGRAPH).flatMap { p -> if (p.length <= max) listOf(p) else p.split(SENTENCE_END) }
            .flatMap { s -> if (s.length <= max) listOf(s) else s.split(' ') }
            .flatMap { w -> if (w.length <= max) listOf(w) else w.chunked(max) }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val result = mutableListOf<String>()
        val current = StringBuilder()
        pieces.forEach { piece ->
            if (current.isNotEmpty() && current.length + 1 + piece.length > max) {
                result += current.toString()
                current.clear()
            }
            if (current.isNotEmpty()) current.append(' ')
            current.append(piece)
        }
        if (current.isNotEmpty()) result += current.toString()
        return result
    }

    /** Drops heading, quote and list markers from the start of a line. */
    private fun blockPrefix(line: String): String =
        line.replace(HEADING, "").replace(QUOTE, "").replace(TASK, "").replace(BULLET, "").replace(NUMBERED, "$1. ")

    private fun inline(text: String, link: String): String = text
        .replace(IMAGE) { m -> m.groupValues[1] }
        .replace(LINK_MD) { m -> m.groupValues[1] }
        .replace(AUTOLINK, Regex.escapeReplacement(link))
        .replace(BARE_URL, Regex.escapeReplacement(link))
        .replace(HTML_TAG, "")
        .replace(INLINE_CODE) { m -> m.groupValues[2] }
        .replace(BOLD_STARS) { m -> m.groupValues[1] }
        .replace(BOLD_UNDERSCORES) { m -> m.groupValues[1] }
        .replace(STRIKE) { m -> m.groupValues[1] }
        .replace(ITALIC_STAR) { m -> m.groupValues[1] }
        .replace(ITALIC_UNDERSCORE) { m -> m.groupValues[1] }
        .replace(ESCAPE) { m -> m.groupValues[1] }
        .replace(SPACES, " ")
        .trim()

    /** Ends a line with punctuation, so the voice pauses between headings and list items. */
    private fun sentence(text: String): String = if (text.last() in ".!?:;…") text else "$text."

    private val THINK = Regex("(?s)<(think|thinking|reasoning)>.*?(</\\1>|$)")
    private val FENCE = Regex("^(`{3,}|~{3,}).*$")
    private val TABLE_RULE = Regex("^\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)*\\|?$")
    private val RULE = Regex("^([-*_])(\\s*\\1){2,}$")
    private val HEADING = Regex("^#{1,6}\\s+")
    private val QUOTE = Regex("^(>\\s?)+")
    private val TASK = Regex("^[-*+]\\s+\\[[ xX]]\\s+")
    private val BULLET = Regex("^[-*+]\\s+")
    private val NUMBERED = Regex("^(\\d+)[.)]\\s+")
    private val IMAGE = Regex("!\\[([^\\]]*)]\\([^)]*\\)")
    private val LINK_MD = Regex("\\[([^\\]]+)]\\([^)]*\\)")
    private val AUTOLINK = Regex("<(https?://|mailto:)[^>\\s]+>")
    private val BARE_URL = Regex("\\bhttps?://[^\\s)]+")
    private val HTML_TAG = Regex("</?[a-zA-Z][^>]*>")
    private val INLINE_CODE = Regex("(`+)(.+?)\\1")
    private val BOLD_STARS = Regex("\\*\\*(.+?)\\*\\*")
    private val BOLD_UNDERSCORES = Regex("(?<![\\w])__(.+?)__(?![\\w])")
    private val STRIKE = Regex("~~(.+?)~~")
    private val ITALIC_STAR = Regex("(?<![\\w*])\\*(?!\\s)(.+?)(?<!\\s)\\*(?![\\w*])")
    private val ITALIC_UNDERSCORE = Regex("(?<![\\w])_(?!\\s)(.+?)(?<!\\s)_(?![\\w])")
    private val ESCAPE = Regex("\\\\([\\\\`*_{}\\[\\]()#+\\-.!|>~])")
    private val SPACES = Regex("[ \\t]+")
    private val BLANKS = Regex("\\n{3,}")
    private val PARAGRAPH = Regex("\\n+")
    private val SENTENCE_END = Regex("(?<=[.!?…])\\s+|(?<=[。！？])")
    private val SENTENCE_STOP = Regex("[.!?…](?=\\s|$)")
}
