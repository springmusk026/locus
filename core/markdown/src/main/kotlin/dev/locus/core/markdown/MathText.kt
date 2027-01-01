package dev.locus.core.markdown

import dev.locus.core.designsystem.LeftToRight
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import com.hrm.latex.parser.LatexParser
import com.hrm.latex.renderer.Latex
import com.hrm.latex.renderer.measure.rememberLatexMeasurer
import com.hrm.latex.renderer.model.LatexConfig
import com.hrm.latex.renderer.model.LatexTheme
import com.mikepenz.markdown.model.DefaultMarkdownInlineContent
import com.mikepenz.markdown.model.MarkdownAnnotator
import com.mikepenz.markdown.model.MarkdownInlineContent
import com.mikepenz.markdown.model.markdownAnnotator
import com.mikepenz.markdown.utils.getUnescapedTextInNode
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import org.intellij.markdown.MarkdownTokenTypes
import java.text.BreakIterator

/**
 * Markdown with its inline maths ready for the renderer: pass all three to `Markdown(...)`, with the typography through
 * [withRoomFor].
 */
@Immutable
class MathText(
    val markdown: String,
    val annotator: MarkdownAnnotator,
    val inlineContent: MarkdownInlineContent,
)

/**
 * Prepares [text] for the Markdown renderer with typeset maths (see [prepareMath]). Inline formulas
 * are measured here, in composition, at [style]'s size and in [color]; a formula that can't be
 * measured shows as its source text. Copying a selection gives the LaTeX source back.
 */
@Composable
fun rememberMathText(text: String, style: TextStyle, color: Color): MathText {
    // From the cache: a reply scrolled back into view isn't prepared again.
    val prepared = remember(text) { PreparedMath[text] }
    // Most replies have no maths: no measurer, no fonts loaded.
    if (prepared.formulas.isEmpty()) {
        return remember(prepared) { MathText(prepared.markdown, isolatingCode(), DefaultMarkdownInlineContent(emptyMap())) }
    }
    val config = remember(style.fontSize, color) { latexConfig(style.fontSize, color) }
    val measurer = rememberLatexMeasurer(config)
    val contents: Map<String, InlineTextContent> = remember(prepared, config, measurer) {
        buildMap {
            prepared.formulas.forEachIndexed { index, formula ->
                val content = runCatching { measurer.inlineContent(mathMinus(formula.latex), config) }.getOrNull()
                if (content != null) put(inlineTag(placeholderFor(index, prepared.base)), content)
            }
        }
    }
    val inlineContent = remember(contents) { DefaultMarkdownInlineContent(contents) }
    val annotator = remember(prepared, contents) { isolatingCode(mathAnnotator(prepared, contents.keys)) }
    return remember(prepared, annotator, inlineContent) { MathText(prepared.markdown, annotator, inlineContent) }
}

/**
 * Replaces placeholder characters in text tokens with their formula: the measured inline content if
 * there is one, else the formula's source. The words after a typeset formula are [appendWords].
 */
internal fun mathAnnotator(prepared: PreparedMarkdown, typeset: Set<String>): MarkdownAnnotator {
    if (prepared.formulas.isEmpty()) return markdownAnnotator()
    return markdownAnnotator { content, child ->
        if (child.type != MarkdownTokenTypes.TEXT) return@markdownAnnotator false
        val raw = child.getUnescapedTextInNode(content)
        var after = prepared.formulaBefore(content, child.startOffset)
        if (!after && raw.none { prepared.formulaAt(it) != null }) return@markdownAnnotator false
        var from = 0
        raw.forEachIndexed { i, c ->
            val formula = prepared.formulaAt(c) ?: return@forEachIndexed
            appendWords(raw.substring(from, i), after)
            from = i + 1
            val tag = inlineTag(c)
            if (tag in typeset) appendInlineContent(tag, formula.source) else append(formula.source)
            after = after || tag in typeset
        }
        appendWords(raw.substring(from), after)
        true
    }
}

/** Whether a formula stands before [offset] in the same paragraph. */
private fun PreparedMarkdown.formulaBefore(content: String, offset: Int): Boolean {
    val paragraph = content.lastIndexOf("\n\n", offset - 1).coerceAtLeast(0)
    return (paragraph until offset).any { formulaAt(content[it]) != null }
}

/**
 * [words], each piece a line can end after in a span of its own when they come [afterFormula]. Android's `StaticLayout`
 * starts a line with the last line's height when the break falls inside a span, so every line after a tall formula would
 * stay as tall as it (#896). A break at a span's end starts afresh.
 */
private fun AnnotatedString.Builder.appendWords(words: String, afterFormula: Boolean) {
    if (!afterFormula) {
        append(words)
        return
    }
    val breaks = BreakIterator.getLineInstance().apply { setText(words) }
    var from = 0
    while (from < words.length) {
        val end = breaks.next()
        withStyle(OwnSpan) { append(words.substring(from, end)) }
        from = end
    }
}

/** Shifts nothing (it rounds to 0 px), but is a span Android measures on its own. Exactly 0 makes no span at all. */
private val OwnSpan = SpanStyle(baselineShift = BaselineShift(1e-6f))

/** The inline content that takes the place of [placeholder]. */
internal fun inlineTag(placeholder: Char) = "locus-math-${placeholder.code}"

/** [prepareMath]'s results for the texts shown lately, kept across compositions ([TextCache]). */
internal val PreparedMath = TextCache<String, PreparedMarkdown>(maxChars = 256 * 1024, chars = { it.length }, compute = ::prepareMath)

private fun latexConfig(fontSize: TextUnit, color: Color): LatexConfig {
    val size = if (fontSize.isSpecified) fontSize else 16.sp // design-exception: LaTeX needs an absolute size; bodyLarge's when the style has none
    val theme = if (color.luminance() > 0.5f) LatexTheme.dark(color, Color.Transparent) else LatexTheme.light(color, Color.Transparent)
    return LatexConfig(fontSize = size, theme = theme)
}

/**
 * A display formula: centred, scrolling sideways when wider than the screen. A formula the parser
 * reports errors for shows [fallback] (its source) instead.
 */
@Composable
fun MathBlock(latex: String, style: TextStyle, color: Color, fallback: @Composable () -> Unit) {
    val ok = remember(latex) { runCatching { LatexParser().parseWithDiagnostics(latex).errors.isEmpty() }.getOrDefault(false) }
    if (!ok || latex.isBlank()) {
        fallback()
        return
    }
    val size = if (style.fontSize.isSpecified) style.fontSize * 1.1f else LocusType.body.fontSize * 1.1f
    val config = remember(size, color) { latexConfig(size, color) }
    // Maths reads left to right, also in an Arabic text: a wide formula scrolls from its left end.
    LeftToRight {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = Spacing.sm)) {
            val width = maxWidth
            Box(Modifier.horizontalScroll(rememberScrollState())) {
                Box(Modifier.widthIn(min = width), contentAlignment = Alignment.Center) {
                    Latex(latex = remember(latex) { mathMinus(latex) }, config = config, isDarkTheme = color.luminance() > 0.5f)
                }
            }
        }
    }
}

/**
 * A minus in maths is U+2212, as wide as "+" and "=", not the hyphen it's typed as ("n - 1" set as
 * "n − 1"). Text inside \text{…} and its kin keeps its hyphens ("well-known").
 */
internal fun mathMinus(latex: String): String {
    if ('-' !in latex) return latex
    val out = StringBuilder(latex.length)
    var textDepth = 0 // brace depth inside a text command; 0 outside one
    var i = 0
    while (i < latex.length) {
        val c = latex[i]
        if (textDepth == 0 && c == '\\') {
            val name = TextCommands.firstOrNull { latex.startsWith(it, i) && latex.getOrNull(i + it.length) == '{' }
            if (name != null) {
                out.append(name).append('{')
                i += name.length + 1
                textDepth = 1
                continue
            }
        }
        when {
            textDepth > 0 && c == '{' -> textDepth++
            textDepth > 0 && c == '}' -> textDepth--
        }
        if (c == '-' && textDepth == 0) out.append("\\mathbin{\u2212}") else out.append(c)
        i++
    }
    return out.toString()
}

private val TextCommands = listOf("\\text", "\\textrm", "\\textit", "\\textbf", "\\mathrm", "\\mbox", "\\operatorname")
