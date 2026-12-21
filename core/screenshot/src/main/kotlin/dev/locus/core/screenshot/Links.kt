package dev.locus.core.screenshot

import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString

/** Links in text, for [A11yRules]: which are part of a paragraph, and the text a link reads. */
internal object Links {

    /**
     * Whether [node] is a link inside a paragraph: its text holds more than links ("Read the guide first").
     * Compose leaves such a link's tap box out of the accessibility tree (`isAccessibilityIgnoredLink`),
     * TalkBack reads and opens it through the paragraph, and WCAG 2.5.8 exempts targets inside a sentence.
     * A text that is all link ("Open the guide") stands on its own and is checked as a control.
     */
    fun inParagraph(node: SemanticsNode): Boolean =
        SemanticsProperties.LinkTestMarker in node.config && texts(node).any { !it.isAllLink() }

    /** The texts [link] sits in: its node's parent's, those with links in them. */
    fun texts(link: SemanticsNode): List<AnnotatedString> =
        if (SemanticsProperties.LinkTestMarker !in link.config) {
            emptyList()
        } else {
            link.parent?.config?.getOrNull(SemanticsProperties.Text).orEmpty().filter { it.getLinkAnnotations(0, it.length).isNotEmpty() }
        }

    private fun AnnotatedString.isAllLink(): Boolean {
        val covered = BooleanArray(length)
        getLinkAnnotations(0, length).forEach { range -> for (i in range.start until range.end) covered[i] = true }
        return indices.all { covered[it] || this[it].isWhitespace() }
    }
}
