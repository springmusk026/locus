package dev.locus.feature.chat

import androidx.compose.ui.text.AnnotatedString
import com.mikepenz.markdown.model.MarkdownAnnotator
import com.mikepenz.markdown.model.markdownAnnotator
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import java.util.Collections
import java.util.WeakHashMap

/**
 * Where in a reply to begin reading aloud (docs/design/voice-mode.md, "Read from here"): [before], the Markdown ahead of
 * the block the selection begins in, which says how many paragraphs to pass, and [words], the selection's first ones.
 */
internal class ReadFrom(val before: String, val words: String) {

    /** The sentence of [text] to begin with. [spoken]: what is said for a piece of the reply's Markdown. */
    fun sentence(text: SpokenText, spoken: (String) -> SpokenText): Int = text.find(words, near = spoken(before).paragraphs)

    companion object {
        /** On a block's text as it is drawn: where the block begins in the reply's Markdown. A table's cells have the table's. */
        private const val BLOCK = "locus-read-block"

        /** [base] with each block's text tagged with [BLOCK], as [QuoteText.cellAnnotator] tags a cell. */
        fun annotator(base: MarkdownAnnotator): MarkdownAnnotator {
            val tagged: MutableSet<AnnotatedString.Builder> = Collections.newSetFromMap(WeakHashMap())
            return markdownAnnotator(base.config) { content, child ->
                if (tagged.add(this)) pushStringAnnotation(BLOCK, start(child).toString())
                base.annotate?.invoke(this, content, child) ?: false
            }
        }

        private fun start(node: ASTNode): Int =
            (generateSequence(node) { it.parent }.firstOrNull { it.type == GFMElementTypes.TABLE } ?: node).startOffset

        /** The place of the selected [texts] in [markdown]; null for one in code alone, which isn't read. */
        fun of(markdown: String, texts: List<AnnotatedString>): ReadFrom? = texts.firstNotNullOfOrNull { text ->
            // A link's text may have a tag of its own inside its block's.
            val block = text.getStringAnnotations(BLOCK, 0, text.length).minOfOrNull { it.item.toInt() } ?: return@firstNotNullOfOrNull null
            ReadFrom(markdown.take(block).substringBeforeLast('\n', missingDelimiterValue = ""), text.text)
        }
    }
}
