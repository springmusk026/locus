package dev.locus.feature.chat

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import dev.locus.core.agent.SecretScrubber
import dev.locus.core.designsystem.LocusFeedback
import dev.locus.core.designsystem.Tone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Sharing one reply as Markdown or as a picture (docs/design/publish.md, "Share one reply"). What is shared is the
 * stored reply, scrubbed as Share chat scrubs: the vault's values and every key, password and token become `[redacted]`
 * ([ChatExport.redactTokens]), and what the vault scrubbed already stays scrubbed.
 */
internal object ReplyShare {
    /** A reply longer than this is never composed into a picture. */
    const val MAX_IMAGE_CHARS = 12_000

    /** The tallest picture made: one bitmap, within what a texture can hold. */
    const val MAX_IMAGE_PX = 8_192

    private val NAME_STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HHmmss", Locale.ROOT) // design-exception: machine format for file names

    // Code spans are matched first so an image written inside one is left alone.
    private val INLINE = Regex(
        """(?<code>(`+).+?\2)""" +
            """|(?<image>!\[(?<alt>[^\]]*)]\(\s*(?:<[^>]*>|(?:[^()\s]|\([^()]*\))*)""" +
            """(?:\s+(?:"[^"]*"|'[^']*'|\([^)]*\)))?\s*\))""" +
            """|(?<html><img\b[^>]*>)""",
        RegexOption.IGNORE_CASE,
    )
    private val HTML_ALT = Regex("""\balt\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
    private val FENCE = Regex("""^ {0,3}(`{3,}|~{3,})""")

    /** The reply as shared text: redacted with [scrubber] (the vault's, when shared) and trimmed. */
    fun markdown(text: String, scrubber: SecretScrubber = ChatExport.PATTERNS_ONLY): String = ChatExport.redactTokens(text, scrubber).trim()

    /**
     * [markdown] as it is shared: under a line in italics ([note]) that says an AI wrote it. First, so an unclosed fence
     * in the reply can't swallow it, as in what the agent sends (docs/design/ai-marks.md).
     */
    fun shared(text: String, note: String, scrubber: SecretScrubber = ChatExport.PATTERNS_ONLY): String = "_${note}_\n\n" + markdown(text, scrubber)

    /** [forImage] with the scrubber's patterns only, for tests and previews. */
    fun forImage(text: String, placeholder: (alt: String) -> String): String = forImage(text, ChatExport.PATTERNS_ONLY, placeholder)

    /**
     * The Markdown for the picture: [markdown] (scrubbed with [scrubber]) with each image replaced by an italic line from
     * [placeholder] (given its alt text), since the picture draws no images and never fetches any. Images in fenced code
     * stay as written.
     */
    fun forImage(text: String, scrubber: SecretScrubber, placeholder: (alt: String) -> String): String {
        var fence: String? = null
        return markdown(text, scrubber).lines().joinToString("\n") { line ->
            val open = fence
            val marker = FENCE.find(line)?.groupValues?.get(1)
            when {
                open == null && marker != null -> {
                    fence = marker
                    line
                }
                open != null -> {
                    if (closes(open, marker, line)) fence = null
                    line
                }
                else -> replaceImages(line, placeholder)
            }
        }
    }

    /** A fence closes on a line of its own character, at least as long as the one that opened it. */
    private fun closes(open: String, marker: String?, line: String): Boolean =
        marker != null && marker[0] == open[0] && marker.length >= open.length && line.trim() == marker

    private fun replaceImages(line: String, placeholder: (String) -> String): String =
        INLINE.replace(line) { m ->
            when {
                m.groups["code"] != null -> m.value
                m.groups["image"] != null -> "*" + placeholder(m.groups["alt"]?.value.orEmpty().trim()) + "*"
                else -> {
                    val alt = HTML_ALT.find(m.value)?.let { it.groups[1]?.value ?: it.groups[2]?.value }.orEmpty()
                    "*" + placeholder(alt.trim()) + "*"
                }
            }
        }

    /** True for a reply too long to draw as a picture; checked before anything is composed. */
    fun tooLongForImage(text: String): Boolean = text.length > MAX_IMAGE_CHARS

    /** The most pixels one picture holds (64 MB as ARGB), so a wide tablet sheet can't ask for more. */
    const val MAX_IMAGE_PIXELS = 16_000_000L

    /** True when a card [widthPx] by [heightPx] can be made into one bitmap. */
    fun fitsImage(widthPx: Int, heightPx: Int): Boolean =
        widthPx > 0 && heightPx in 1..MAX_IMAGE_PX && widthPx.toLong() * heightPx <= MAX_IMAGE_PIXELS

    /** "Locus reply 2025-03-01 142530.png", in [zone]. */
    fun fileName(now: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        "Locus reply ${NAME_STAMP.format(Instant.ofEpochMilli(now).atZone(zone))}.png"
}

/**
 * Offers the reply as Markdown in the system chooser, scrubbed with the vault's values ([exportScrub]); apps that
 * only take plain text are listed too. Nothing is sent until the user picks an app.
 */
internal suspend fun shareReplyMarkdown(context: Context, text: String, feedback: LocusFeedback) {
    val scrub = exportScrub(context)
    val md = withContext(Dispatchers.Default) { ReplyShare.shared(text, context.getString(R.string.chat_share_reply_footer), scrub.scrubber) }
    val primary = Intent(Intent.ACTION_SEND).setType("text/markdown").putExtra(Intent.EXTRA_TEXT, md)
    val plain = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, md)
    val chooser = Intent.createChooser(primary, null).putExtra(Intent.EXTRA_ALTERNATE_INTENTS, arrayOf(plain))
    try {
        context.startActivity(chooser)
        if (!scrub.keysRead) tellKeysNotRead(context)
    } catch (_: ActivityNotFoundException) {
        feedback.show(context.getString(R.string.chat_share_no_app, "Markdown"), Tone.Critical)
    }
}
