package dev.locus.feature.chat

import dev.locus.core.markdown.isolatingCode
import dev.locus.core.markdown.byContent
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.MarkdownTypography
import com.mikepenz.markdown.model.MarkdownAnimations
import com.mikepenz.markdown.model.markdownAnimations
import com.mikepenz.markdown.model.StreamingMarkdownState
import com.mikepenz.markdown.model.rememberStreamingMarkdownState
import dev.locus.core.designsystem.CodeTextStyle
import dev.locus.core.designsystem.InlineCodeChip
import dev.locus.core.markdown.inlineCodeChips
import androidx.compose.ui.graphics.Color
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.inTranscript
import dev.locus.core.markdown.rememberMathText
import dev.locus.core.markdown.withRoomFor
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/**
 * Chat-sized headings; the library defaults are display sizes. Shared so streamed and saved text look identical.
 * Every style is at the transcript's text size (Settings → Appearance, [inTranscript]), code blocks too.
 */
@Composable
private fun chatTypography(): MarkdownTypography {
    // The library's own quote, table and alert-title styles, kept as they are at the default size.
    val library = markdownTypography() // design-exception: its code styles are not used
    return markdownTypography(
        h1 = LocusType.screenTitle.inTranscript(),
        h2 = LocusType.stateTitle.inTranscript(),
        h3 = LocusType.cardTitle.inTranscript(),
        h4 = LocusType.cardTitle.inTranscript(),
        h5 = LocusType.label.inTranscript(),
        h6 = LocusType.label.inTranscript(),
        text = LocusType.body.inTranscript(),
        paragraph = LocusType.body.inTranscript(),
        code = CodeTextStyle.inTranscript(),
        // The list markers ("1.", "•"): the library's default is bodyLarge, the same as body, unscaled.
        ordered = LocusType.body.inTranscript(),
        bullet = LocusType.body.inTranscript(),
        list = LocusType.body.inTranscript(),
        // Block quotes, tables (their header row; cells take [text]) and alert titles scale with the paragraphs.
        quote = library.quote.inTranscript(),
        table = library.table.inTranscript(),
        alertTitle = library.alertTitle.inTranscript(),
        // Inline code is a tight chip ([inlineCodeChips]), mono a little under the prose's size (in em, so it
        // follows the prose's transcript size by itself).
        inlineCode = InlineCodeChip.style,
    ).byContent()
}

/** The renderer's colours with inline code's chip fill ([InlineCodeChip.fill]); [text] for a muted block. */
@Composable
private fun chatColors(text: Color? = null) = if (text == null) {
    com.mikepenz.markdown.m3.markdownColor(inlineCodeBackground = InlineCodeChip.fill)
} else {
    com.mikepenz.markdown.m3.markdownColor(text = text, inlineCodeBackground = InlineCodeChip.fill)
}

/**
 * GitHub-flavoured Markdown for a saved message. Parsed during composition ([rememberSavedMarkdown]) rather
 * than asynchronously: the async default first lays out an empty loading state, so a message would appear
 * at zero height and then grow, which made the list jump and broke scrolling to the end on open.
 * Maths is typeset (see [rememberMathText]); copying a selection gives its LaTeX source. [quotable]: a reply in a chat
 * that quotes ([LocalQuoteHandler]) offers Quote in its selection's toolbar ([QuotableSelection]), and with [onReadFrom] to
 * read it aloud from there.
 */
@Composable
internal fun AssistantMarkdown(text: String, quotable: Boolean = false, onReadFrom: ((ReadFrom) -> Unit)? = null) {
    val math = rememberMathText(text, LocusType.body.inTranscript(), MaterialTheme.colorScheme.onBackground)
    val state = rememberSavedMarkdown(math.markdown)
    val annotator = remember(math.annotator, onReadFrom != null) { if (onReadFrom == null) math.annotator else ReadFrom.annotator(math.annotator) }
    val readFrom = remember(math.markdown, onReadFrom) { onReadFrom?.let { ReadFromHere(math.markdown, it) } }
    GuardedLinks {
    QuotableSelection(quotable, readFrom) {
        Markdown(
            state,
            typography = chatTypography().withRoomFor(math),
            colors = chatColors(),
            extendedSpans = inlineCodeChips(),
            components = SavedChatComponents,
            annotator = annotator,
            inlineContent = math.inlineContent,
            animations = stillText(),
            modifier = Modifier.fillMaxWidth(),
        )
    }
    }
}

/**
 * A reply for the picture Share as image makes: the chat's own renderer, typography and colours, without selection
 * or links, and with [LocalStillPicture] set so nothing in it needs a scroll, a tap or a web view.
 */
@Composable
internal fun ShareMarkdown(text: String) {
    val math = rememberMathText(text, LocusType.body.inTranscript(), MaterialTheme.colorScheme.onBackground)
    val state = rememberSavedMarkdown(math.markdown)
    CompositionLocalProvider(LocalStillPicture provides true) {
        Markdown(
            state,
            typography = chatTypography().withRoomFor(math),
            colors = chatColors(),
            extendedSpans = inlineCodeChips(),
            components = SavedChatComponents,
            annotator = math.annotator,
            inlineContent = math.inlineContent,
            animations = stillText(),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** Kept reasoning: the same Markdown, smaller and muted so it reads as an aside, not the answer. */
@Composable
internal fun ThoughtMarkdown(text: String) {
    val body = LocusType.rowSupporting
    val math = rememberMathText(text, body, MaterialTheme.colorScheme.onSurfaceVariant)
    val state = rememberSavedMarkdown(math.markdown)
    GuardedLinks {
    SelectionContainer {
        Markdown(
            state,
            annotator = math.annotator,
            inlineContent = math.inlineContent,
            colors = chatColors(text = MaterialTheme.colorScheme.onSurfaceVariant),
            extendedSpans = inlineCodeChips(),
            typography = markdownTypography(
                h1 = LocusType.cardTitle,
                h2 = LocusType.cardTitle,
                h3 = LocusType.label,
                h4 = LocusType.label,
                h5 = LocusType.label,
                h6 = LocusType.label,
                text = body,
                paragraph = body,
                code = CodeTextStyle,
                inlineCode = InlineCodeChip.style,
            ).byContent().withRoomFor(math),
            components = SavedChatComponents,
            animations = stillText(),
            modifier = Modifier.fillMaxWidth(),
        )
    }
    }
}

/**
 * The reply while it streams. Maths shows as source until the reply is saved, so nothing flickers
 * while delimiters arrive; a mermaid or math fence renders once its closing fence has arrived (see
 * [chatMarkdownComponents]). Uses the library's append-only streaming state (0.46.0): finished blocks
 * stay parsed and keep their composition, and only the unfinished tail is re-parsed. Deltas are
 * appended at most every [STREAM_TICK_MS], so a burst of tiny deltas costs one parse and one layout.
 * If the text stops extending what was appended (a new step or a retry), the state starts over. [quotable] as
 * [AssistantMarkdown]'s: a reply still being written can be quoted too. Callers show it once [replyShows].
 */
@Composable
internal fun StreamingAssistantMarkdown(text: String, quotable: Boolean = false) {
    val tracker = remember { StreamTracker() }
    if (!text.startsWith(tracker.base)) tracker.generation++
    tracker.base = text
    val latest by rememberUpdatedState(text)
    key(tracker.generation) {
        val state = rememberStreamingMarkdownState()
        // A new state gets the text at once, so it's drawn in this frame, where the caller's status line was;
        // appended by the effect below, it came a frame later.
        val first = remember(state) { text.also { state.appendNow(it) } }
        LaunchedEffect(state) {
            var sent = first.length
            snapshotFlow { latest }.conflate().collect { now ->
                if (now.length > sent) {
                    state.append(now.substring(sent))
                    sent = now.length
                }
                delay(STREAM_TICK_MS)
            }
        }
        GuardedLinks {
            QuotableSelection(quotable) {
                Markdown(
                    streamingMarkdownState = state,
                    typography = chatTypography(),
                    colors = chatColors(),
                    extendedSpans = inlineCodeChips(),
                    components = StreamingChatComponents,
                    annotator = remember { isolatingCode() },
                    animations = stillText(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

private const val STREAM_TICK_MS = 48L

/** [StreamingMarkdownState.append], run here: it parses on the caller's thread and suspends only while another append holds its lock. */
private fun StreamingMarkdownState.appendNow(text: String) {
    suspend { append(text) }.startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })
}

/**
 * Whether streamed reply [text] has anything for [StreamingAssistantMarkdown] to draw: more than blank lines and a
 * block's opening marks (`## `, `- `, `1. `, `> `, emphasis), and for a code fence, more than its first line.
 * Until then the renderer draws nothing or an empty block, so the status line in the reply's place stays.
 */
internal fun replyShows(text: String): Boolean {
    var start = 0
    var shows: Boolean? = null
    while (shows == null && start < text.length) {
        val end = text.indexOf('\n', start).let { if (it < 0) text.length else it }
        val line = text.substring(start, end)
        shows = when {
            // Its card shows once something follows the fence's line.
            FENCE_OPENING.containsMatchIn(line) -> end + 1 < text.length
            line.replaceFirst(OPENING_MARKS, "").isNotBlank() -> true
            else -> null
        }
        start = end + 1
    }
    return shows == true
}

private val FENCE_OPENING = Regex("""^ {0,3}(```|~~~)""")
private val OPENING_MARKS = Regex("""^(?:\s|#{1,6}(?=\s|$)|[-+]+(?=\s|$)|\d{1,9}[.)](?=\s|$)|>|[*_`~])*""")

/**
 * Text takes its size at once. The renderer's default animates every paragraph's size ([Modifier.animateContentSize]):
 * a reply being written then ran ahead of its own text, so the list, which follows the end, jumped past it and slid
 * back with each new paragraph, and lines showed cut off until the animation caught up.
 */
@Composable
private fun stillText(): MarkdownAnimations = markdownAnimations(animateTextSize = { this })

private class StreamTracker {
    var base: String = ""
    var generation: Int = 0
}
