package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.AnnotatedString
import com.mikepenz.markdown.model.State
import com.mikepenz.markdown.model.parseMarkdown
import dev.locus.core.markdown.TextCache
import dev.snipme.highlights.model.SyntaxLanguage
import dev.snipme.highlights.model.SyntaxThemes

/*
 * What a saved message's text becomes on screen, kept across compositions (TextCache): a reply that
 * scrolls out of the transcript and back in is drawn from here, not parsed again on the main thread.
 * Keyed by the text itself, so an edited or regenerated message (new text) is parsed afresh. Only
 * finished text comes here; a reply still streaming has its own state (StreamingAssistantMarkdown,
 * and code blocks highlight off the main thread while they stream).
 */

/** Parsed Markdown of saved messages, as `rememberMarkdownState(..., immediate = true)` parsed it. */
internal val SavedMarkdown = TextCache<String, State>(maxChars = 128 * 1024, chars = { it.length }, compute = { parseMarkdown(it) })

/**
 * The parsed [markdown], ready on the first frame (no loading state, so no jump as a message appears),
 * and parsed once for as long as [SavedMarkdown] keeps it.
 */
@Composable
internal fun rememberSavedMarkdown(markdown: String): State = remember(markdown) { SavedMarkdown[markdown] }

/** A finished code block to colour: its text, language and whether the theme is dark. */
internal data class HighlightKey(val code: String, val language: SyntaxLanguage, val dark: Boolean)

/** Highlighted finished code blocks (small enough to colour during composition). */
internal val SavedHighlights = TextCache<HighlightKey, AnnotatedString>(maxChars = 64 * 1024, chars = { it.code.length }) {
    highlightCode(it.code, it.language, SyntaxThemes.atom(darkMode = it.dark))
}
