package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import dev.snipme.highlights.Highlights
import dev.snipme.highlights.model.BoldHighlight
import dev.snipme.highlights.model.ColorHighlight
import dev.snipme.highlights.model.SyntaxLanguage
import dev.snipme.highlights.model.SyntaxTheme
import dev.snipme.highlights.model.SyntaxThemes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

/**
 * The highlighted code. Small finished blocks highlight during composition so a saved message never
 * flashes uncoloured; everything else highlights off the main thread, and [shownCode] says what shows
 * until a pass is done. A long block that is still growing waits for appends to pause, so it isn't re-highlighted
 * on every tick; finished blocks don't change, so they get coloured once.
 */
@Composable
internal fun rememberHighlighted(code: String, syntax: SyntaxLanguage?, isDark: Boolean, streaming: Boolean): AnnotatedString {
    if (syntax == null) return remember(code) { AnnotatedString(code) }
    // Small and finished, from the cache: a block scrolled back into view isn't highlighted again.
    val saved = !streaming && code.length <= IMMEDIATE_HIGHLIGHT_CHARS
    return if (saved) remember(code, syntax, isDark) { SavedHighlights[HighlightKey(code, syntax, isDark)] } else rememberColouring(code, syntax, isDark, streaming)
}

/** [rememberHighlighted] for a block being written or a long one: coloured off the main thread. */
@Composable
private fun rememberColouring(code: String, syntax: SyntaxLanguage, isDark: Boolean, streaming: Boolean): AnnotatedString {
    val theme = remember(isDark) { SyntaxThemes.atom(darkMode = isDark) }
    val now by rememberUpdatedState(code)
    // Never empty: a block that ends is composed afresh, and an empty card for a frame would make the chat jump.
    val first = remember(syntax, theme) { firstColours(code, syntax, isDark) }
    val latest by produceState(first, syntax, theme) {
        // One pass at a time, always ending with the newest text: a pass isn't cancelled by the next append, so a
        // slow one still shows.
        snapshotFlow { now }.conflate().collect { text ->
            if (streaming && text.length > STREAMING_HIGHLIGHT_CHARS) settle { now }
            val newest = now
            value = withContext(Dispatchers.Default) { highlightCode(newest, syntax, theme) }
            if (streaming) lastStreamed = StreamedColours(HighlightKey(newest, syntax, isDark), value)
        }
    }
    return remember(latest, code, streaming) { shownCode(latest, code, streaming) }
}

/**
 * What a block starts with: a small one's colours at once, a longer one's as far as it was just coloured while being
 * written ([colouredSoFar]), else the plain text.
 */
private fun firstColours(code: String, syntax: SyntaxLanguage, isDark: Boolean): AnnotatedString {
    if (code.length <= IMMEDIATE_HIGHLIGHT_CHARS) return highlightCode(code, syntax, SyntaxThemes.atom(darkMode = isDark))
    return colouredSoFar(lastStreamed, code, syntax, isDark)
}

/**
 * [code] with the colours [last] has for its beginning: a block's last characters often arrive together with its closing
 * fence, after the last colouring, and showing all of it plain for that would flash.
 */
internal fun colouredSoFar(last: StreamedColours?, code: String, syntax: SyntaxLanguage, isDark: Boolean): AnnotatedString {
    val seen = last?.takeIf { it.key.language == syntax && it.key.dark == isDark }?.colours
    return when {
        seen == null -> AnnotatedString(code)
        seen.text.startsWith(code) -> seen.subSequence(0, code.length) // the block lost its last line break
        else -> shownCode(seen, code, streaming = false)
    }
}

/** The newest colours of a block being written, for the finished block that replaces it. */
@Volatile private var lastStreamed: StreamedColours? = null

internal class StreamedColours(val key: HighlightKey, val colours: AnnotatedString)

/** Waits until [text] has stayed the same for [STREAMING_SETTLE_MS]. */
private suspend fun settle(text: () -> String) {
    do {
        val before = text()
        delay(STREAMING_SETTLE_MS)
    } while (text() != before)
}

/**
 * What a block shows while [latest] is the newest coloured text and [code] the newest text. A block being written waits
 * the frame or two its colours take, so a new line never shows plain first and then changes colour; a long one, coloured
 * only once appends pause, shows its new text plain meanwhile.
 */
internal fun shownCode(latest: AnnotatedString, code: String, streaming: Boolean): AnnotatedString = when {
    latest.text == code -> latest
    !code.startsWith(latest.text) -> AnnotatedString(code)
    streaming && code.length <= STREAMING_HIGHLIGHT_CHARS -> latest
    latest.text.isEmpty() -> AnnotatedString(code)
    else -> buildAnnotatedString {
        append(latest)
        append(code.substring(latest.length))
    }
}

private const val IMMEDIATE_HIGHLIGHT_CHARS = 1_500
private const val STREAMING_HIGHLIGHT_CHARS = 4_000
private const val STREAMING_SETTLE_MS = 400L

/*
 * Adapted from buildHighlightedAnnotatedString in multiplatform-markdown-renderer-code 0.46.0
 * (MarkdownHighlightedCode.kt, Copyright Mike Penz, Apache License 2.0). Changed: a fresh
 * Highlights.Builder per call, because the builder is mutable and calls may run concurrently; spans
 * outside the text are skipped.
 */
internal fun highlightCode(code: String, language: SyntaxLanguage, theme: SyntaxTheme): AnnotatedString {
    val highlights = Highlights.Builder().code(code).language(language).theme(theme).build().getHighlights()
    return buildAnnotatedString {
        append(code)
        highlights.forEach {
            val start = it.location.start
            val end = it.location.end
            if (start < 0 || end > code.length || start >= end) return@forEach
            val style = when (it) {
                is ColorHighlight -> SpanStyle(color = Color(it.rgb).copy(alpha = 1f))
                is BoldHighlight -> SpanStyle(fontWeight = FontWeight.Bold)
            }
            addStyle(style, start, end)
        }
    }
}
