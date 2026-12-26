package dev.locus.feature.chat

import androidx.compose.ui.text.AnnotatedString
import com.mikepenz.markdown.model.MarkdownAnnotator
import com.mikepenz.markdown.model.markdownAnnotator
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import java.util.Collections
import java.util.WeakHashMap

/**
 * A selection in a reply as plain text to quote (docs/design/quote-reply.md, "Selection"). A selection gives one text
 * per block it touches ([androidx.compose.foundation.text.selection.SelectionState.selectedTexts]); [of] joins them:
 *
 * - paragraphs, headings and list items one line each, a list marker (a text of its own) joined to its item;
 * - a table's cells one line per row, ` | ` between them: each cell's text carries [CELL] (`row,column`), set where
 *   [ChatTable] renders cells ([cellAnnotator]);
 * - code as it is, indentation kept: a code card's text carries [CODE] ([LocusCodeCard]);
 * - inline maths as its LaTeX source, which is what the renderer puts in the text, as Copy gives.
 *
 * Then the ends are trimmed, three or more line breaks become two, and what inline content leaves behind (zero-width
 * and replacement characters) goes.
 */
internal object QuoteText {
    /** On a table cell's text: its `row,column` (the header row is 0). */
    const val CELL = "locus-quote-cell"

    /** On a code card's text: the whole of it is code. */
    const val CODE = "locus-quote-code"

    fun of(texts: List<AnnotatedString>): String {
        val out = StringBuilder()
        var row: String? = null
        var marker = false
        texts.forEach { t ->
            val cell = t.getStringAnnotations(CELL, 0, t.length).firstOrNull()?.item
            val code = t.getStringAnnotations(CODE, 0, t.length).isNotEmpty()
            val text = if (code) t.text.trimEnd('\n') else t.text.trim()
            if (text.isEmpty()) return@forEach
            val cellRow = cell?.substringBefore(',')
            when {
                cellRow != null && cellRow == row -> out.append(" | ")
                out.isEmpty() -> Unit
                marker -> out.append(' ')
                else -> out.append('\n')
            }
            out.append(text)
            row = cellRow
            marker = cell == null && !code && LIST_MARKER.matches(text)
        }
        return tidy(out.toString())
    }

    /**
     * [text] without inline content's leftovers, its runs of blank lines cut to one, trimmed. Only line breaks go from
     * its start: every block but code is trimmed already, and code's indentation stays.
     */
    fun tidy(text: String): String = text.replace(LEFTOVERS, "").replace(BLANK_RUNS, "\n\n").trimStart('\n').trimEnd()

    /**
     * [base] (the reply's maths) with each table cell's text tagged with [CELL] as the renderer builds it, so the tag is
     * in the selection's texts. A cell's first child pushes the tag, which runs to the end of the cell's text.
     */
    fun cellAnnotator(base: MarkdownAnnotator): MarkdownAnnotator {
        val tagged: MutableSet<AnnotatedString.Builder> = Collections.newSetFromMap(WeakHashMap())
        return markdownAnnotator(base.config) { content, child ->
            val cell = child.parent?.takeIf { it.type == GFMTokenTypes.CELL }
            if (cell != null && tagged.add(this)) pushStringAnnotation(CELL, position(cell))
            base.annotate?.invoke(this, content, child) ?: false
        }
    }

    /** `row,column` of [cell]: its row among the table's header and rows, its place among the row's cells. */
    private fun position(cell: ASTNode): String {
        val line = cell.parent
        val table = line?.parent
        val row = table?.children?.filter { it.type == GFMElementTypes.HEADER || it.type == GFMElementTypes.ROW }?.indexOf(line) ?: 0
        val column = line?.children?.filter { it.type == GFMTokenTypes.CELL }?.indexOf(cell) ?: 0
        return "$row,$column"
    }

    /** A list marker on its own: "•", "◦", "-", "1.", "2)". */
    private val LIST_MARKER = Regex("[•◦▪▫‣\\-*+]|\\d{1,9}[.)]")

    /** Zero-width characters, the marks that keep code apart in right-to-left text, and what inline content leaves in a text. */
    private val LEFTOVERS = Regex("[\u200B-\u200D\u2060\u2066-\u2069\uFEFF\uFFFC\uFFFD]")

    private val BLANK_RUNS = Regex("\n[ \t]*\n(?:[ \t]*\n)+")
}
