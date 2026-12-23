package dev.locus.feature.chat

import android.content.res.Resources
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import com.mikepenz.markdown.compose.LocalMarkdownColors
import com.mikepenz.markdown.compose.components.MarkdownComponents
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownCodeBlock
import com.mikepenz.markdown.compose.elements.MarkdownCodeFence
import com.mikepenz.markdown.m3.elements.MarkdownCheckBox
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.CompactIconButton
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.horizontalScrollEdges
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.rememberCopyFeedback
import dev.locus.core.markdown.FenceKind
import dev.locus.core.markdown.MathBlock
import dev.locus.core.markdown.MermaidDiagram
import dev.locus.core.markdown.fenceKind
import dev.locus.core.markdown.artifact.Artifact
import dev.locus.core.markdown.artifact.ArtifactCard
import dev.locus.core.markdown.artifact.parseArtifactFence
import dev.locus.core.markdown.isFenceClosed
import dev.snipme.highlights.Highlights
import dev.snipme.highlights.model.BoldHighlight
import dev.snipme.highlights.model.ColorHighlight
import dev.snipme.highlights.model.SyntaxLanguage
import dev.snipme.highlights.model.SyntaxTheme
import dev.snipme.highlights.model.SyntaxThemes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Markdown components for chat: code fences and indented code render as [LocusCodeCard], except
 * mermaid fences (a diagram) and math fences (a display formula); the checkbox keeps the m3
 * module's default. [streaming] marks the live reply, whose last code block may still be growing.
 */
internal fun chatMarkdownComponents(streaming: Boolean): MarkdownComponents = markdownComponents(
    codeFence = { m ->
        // A saved reply's fences are complete even if the model never closed the last one.
        val closed = !streaming || isFenceClosed(m.node)
        val paragraph = m.typography.paragraph
        MarkdownCodeFence(m.content, m.node, m.typography.code) { code, language, style ->
            ChatFence(code, language, style, streaming, closed, paragraph)
        }
    },
    codeBlock = { m ->
        MarkdownCodeBlock(m.content, m.node, m.typography.code) { code, language, style -> LocusCodeCard(code, language, style, streaming) }
    },
    checkbox = { MarkdownCheckBox(it.content, it.node, it.typography.text) },
    // A table that scrolls sideways shows it at its edges, in Locus's chat and an agent's alike.
    table = { ChatTable(it) },
)

internal val SavedChatComponents = chatMarkdownComponents(streaming = false)
internal val StreamingChatComponents = chatMarkdownComponents(streaming = true)

/**
 * A fenced block: a Mermaid diagram, a display formula or an artifact preview once its fence has closed, else code. Until
 * then, and whenever drawing fails, the source shows as a normal code card.
 */
@Composable
private fun ChatFence(code: String, language: String?, style: TextStyle, streaming: Boolean, closed: Boolean, textStyle: TextStyle) {
    val codeCard = @Composable { LocusCodeCard(code, language, style, streaming) }
    // A web view can't be captured, so a picture of a reply gets the source of a diagram or artifact.
    val still = LocalStillPicture.current
    when (fenceKind(language)) {
        FenceKind.Mermaid -> if (still) codeCard() else MermaidDiagram(code, closed, codeCard)
        // A formula scrolls sideways when wide, so a picture would cut it off: the source wraps instead.
        FenceKind.Math -> if (closed && !still) MathBlock(code, textStyle, LocalMarkdownColors.current.text, codeCard) else codeCard()
        FenceKind.Artifact -> if (closed && !still) ArtifactFenceCard(code, language) else codeCard()
        FenceKind.Code -> codeCard()
    }
}

/** True while a reply is drawn into a picture to share (ReplyShare.kt): nothing there scrolls, plays or can be tapped. */
// A local because it reaches the renderer's components, which take no parameters of ours.
@Suppress("CompositionLocalAllowlist")
internal val LocalStillPicture = staticCompositionLocalOf { false }

/**
 * A code block: language and a copy button on top, highlighted code below that scrolls sideways. In a still
 * picture there is no button and long lines wrap.
 */
@Composable
internal fun LocusCodeCard(code: String, language: String?, style: TextStyle, streaming: Boolean = false) {
    val isDark = Locus.isDark
    val syntax = remember(language) { syntaxLanguageFor(language) }
    val still = LocalStillPicture.current
    CodeSurface(Modifier.fillMaxWidth().padding(vertical = Spacing.xs)) {
        Column {
            // Without the button the label has no height of its own to sit in, so it gets some.
            // The label isn't the code: a selection (Copy, Quote) skips it.
            androidx.compose.foundation.text.selection.DisableSelection {
            Row(Modifier.fillMaxWidth().padding(start = Spacing.md, end = Spacing.xs).then(if (still) Modifier.padding(top = Spacing.sm) else Modifier), verticalAlignment = Alignment.CenterVertically) {
                SupportingText(
                    languageDisplayName(LocalResources.current, language),
                    modifier = Modifier.weight(1f),
                    style = LocusType.mono,
                )
                if (!still) CopyCodeButton(code)
            }
            }
            // A theme switch re-highlights from scratch rather than briefly showing the old colours.
            key(isDark) {
                val highlighted = rememberHighlighted(code, syntax, isDark, streaming)
                // Marked as code, so a quote of a selection keeps its lines and indentation (QuoteText).
                val text = remember(highlighted) {
                    AnnotatedString.Builder(highlighted).apply { addStringAnnotation(QuoteText.CODE, "", 0, highlighted.length) }.toAnnotatedString()
                }
                val scroll = rememberScrollState()
                val padding = Modifier.padding(start = Spacing.md, end = Spacing.md, bottom = Spacing.md)
                Text(
                    text,
                    style = style,
                    color = MaterialTheme.colorScheme.onSurface,
                    softWrap = still,
                    // A long line fades at the edge it runs past, as a wide table does.
                    modifier = Modifier.fillMaxWidth().then(
                        if (still) padding else Modifier.horizontalScrollEdges(scroll).horizontalScroll(scroll).then(padding),
                    ),
                )
            }
        }
    }
}

@Composable
private fun CopyCodeButton(code: String) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    // Android 13+ confirms clipboard writes itself; older versions get our own short confirmation.
    val feedback = rememberCopyFeedback()
    val clipLabel = stringResource(R.string.chat_clip_code)
    if (feedback.shown) {
        SupportingText(stringResource(R.string.chat_code_copied), style = LocusType.mono)
        Spacer(Modifier.size(Spacing.xs))
    }
    CompactIconButton(
        if (feedback.shown) LocusIcons.Check else LocusIcons.Copy,
        stringResource(R.string.chat_code_copy),
        onClick = {
            scope.launch {
                clipboard.setClipEntry(ClipEntry(android.content.ClipData.newPlainText(clipLabel, code)))
                feedback.copied()
            }
        },
    )
}

/**
 * The highlighted code. Small finished blocks highlight during composition so a saved message never
 * flashes uncoloured; everything else highlights off the main thread, and [shownCode] says what shows
 * until a pass is done. A long block that is still growing waits for appends to pause, so it isn't re-highlighted
 * on every tick; finished blocks don't change, so they get coloured once.
 */
@Composable
private fun rememberHighlighted(code: String, syntax: SyntaxLanguage?, isDark: Boolean, streaming: Boolean): AnnotatedString {
    if (syntax == null) return remember(code) { AnnotatedString(code) }
    val theme = remember(isDark) { SyntaxThemes.atom(darkMode = isDark) }
    if (!streaming && code.length <= IMMEDIATE_HIGHLIGHT_CHARS) {
        // From the cache: a block scrolled back into view isn't highlighted again.
        return remember(code, syntax, isDark) { SavedHighlights[HighlightKey(code, syntax, isDark)] }
    }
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
 * What a block starts with: a small one's colours at once, a longer one's if the same text was just coloured (the block
 * as it was while being written), else the plain text.
 */
private fun firstColours(code: String, syntax: SyntaxLanguage, isDark: Boolean): AnnotatedString {
    if (code.length <= IMMEDIATE_HIGHLIGHT_CHARS) return highlightCode(code, syntax, SyntaxThemes.atom(darkMode = isDark))
    return lastStreamed?.takeIf { it.key == HighlightKey(code, syntax, isDark) }?.colours ?: AnnotatedString(code)
}

/** The newest colours of a block being written, for the finished block that replaces it. */
@Volatile private var lastStreamed: StreamedColours? = null

private class StreamedColours(val key: HighlightKey, val colours: AnnotatedString)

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

/** The fence's language word, lowercased: "```Kotlin title=x" gives "kotlin". */
private fun fenceWord(fence: String?): String? =
    fence?.trim()?.split(' ', '\t', '{', ',')?.firstOrNull()?.lowercase()?.takeIf { it.isNotEmpty() }

/**
 * The highlighter's language for a fence tag, or null to show the code plain: no tag, or a language
 * the highlighter doesn't know (JSON, YAML, HTML, SQL, diff…).
 */
internal fun syntaxLanguageFor(fence: String?): SyntaxLanguage? {
    val word = fenceWord(fence) ?: return null
    return when (word) {
        "js", "jsx", "mjs", "cjs", "node" -> SyntaxLanguage.JAVASCRIPT
        "ts", "tsx", "mts" -> SyntaxLanguage.TYPESCRIPT
        "py", "py3", "python3" -> SyntaxLanguage.PYTHON
        "sh", "bash", "zsh", "shell", "console", "shellsession" -> SyntaxLanguage.SHELL
        "kt", "kts" -> SyntaxLanguage.KOTLIN
        "c++", "cc", "cxx", "hpp", "hh" -> SyntaxLanguage.CPP
        "h" -> SyntaxLanguage.C
        "cs", "c#" -> SyntaxLanguage.CSHARP
        "rb" -> SyntaxLanguage.RUBY
        "golang" -> SyntaxLanguage.GO
        "rs" -> SyntaxLanguage.RUST
        "pl" -> SyntaxLanguage.PERL
        "coffee" -> SyntaxLanguage.COFFEESCRIPT
        else -> SyntaxLanguage.getByName(word)?.takeIf { it != SyntaxLanguage.DEFAULT }
    }
}

/**
 * What the card's header calls the language: a proper name for known ones (not translated), else the tag
 * as written. Only "Code" (no tag) and "Text" are words of ours.
 */
internal fun languageDisplayName(resources: Resources, fence: String?): String {
    val word = fenceWord(fence) ?: return resources.getString(R.string.chat_code_language_code)
    return when (syntaxLanguageFor(word)) {
        SyntaxLanguage.JAVASCRIPT -> "JavaScript"
        SyntaxLanguage.TYPESCRIPT -> "TypeScript"
        SyntaxLanguage.PYTHON -> "Python"
        SyntaxLanguage.SHELL -> if (word == "zsh" || word == "bash") word else "Shell"
        SyntaxLanguage.KOTLIN -> "Kotlin"
        SyntaxLanguage.CPP -> "C++"
        SyntaxLanguage.C -> "C"
        SyntaxLanguage.CSHARP -> "C#"
        SyntaxLanguage.RUBY -> "Ruby"
        SyntaxLanguage.GO -> "Go"
        SyntaxLanguage.RUST -> "Rust"
        SyntaxLanguage.PERL -> "Perl"
        SyntaxLanguage.COFFEESCRIPT -> "CoffeeScript"
        SyntaxLanguage.JAVA -> "Java"
        SyntaxLanguage.DART -> "Dart"
        SyntaxLanguage.SWIFT -> "Swift"
        SyntaxLanguage.PHP -> "PHP"
        else -> when (word) {
            "json" -> "JSON"
            "yaml", "yml" -> "YAML"
            "html" -> "HTML"
            "xml" -> "XML"
            "css" -> "CSS"
            "sql" -> "SQL"
            "toml" -> "TOML"
            "md", "markdown" -> "Markdown"
            "diff", "patch" -> "Diff"
            "text", "txt", "plaintext" -> resources.getString(R.string.chat_code_language_text)
            "mermaid" -> "Mermaid"
            "math", "latex", "tex" -> "LaTeX"
            else -> fence!!.trim().split(' ', '\t', '{', ',').first()
        }
    }
}

/** An ```` ```html artifact ```` or ```` ```svg artifact ```` fence, run in the sandbox (docs/design/artifacts.md). */
@Composable
private fun ArtifactFenceCard(code: String, language: String?) {
    val fence = remember(language) { parseArtifactFence(language) } ?: return
    val artifact = remember(code, fence) { Artifact(fence.kind, code, fence.title) }
    ArtifactCard(artifact)
}

/**
 * Colours a diff's code ([dev.locus.core.designsystem.DiffHighlighter]) with the code blocks' own
 * highlighter and theme, choosing the language by the file's extension (`.kt`, `.py`, `.ts`); null, so
 * the diff stays plain, for a file whose language it doesn't know.
 */
internal object ChatDiffHighlighter : dev.locus.core.designsystem.DiffHighlighter {
    private val light by lazy { SyntaxThemes.atom(darkMode = false) }
    private val dark by lazy { SyntaxThemes.atom(darkMode = true) }

    override fun highlight(path: String, code: String, dark: Boolean): AnnotatedString? =
        path.substringAfterLast('/').substringAfterLast('.', "").takeIf { it.isNotEmpty() }
            ?.let(::syntaxLanguageFor)
            ?.let { language -> highlightCode(code, language, if (dark) this.dark else light) }
}
