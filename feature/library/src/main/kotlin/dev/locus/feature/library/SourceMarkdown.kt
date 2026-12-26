package dev.locus.feature.library

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.MarkdownTypography
import dev.locus.core.designsystem.InLayout
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.contentDirection

/**
 * A skill's or an agent's file, rendered. The whole file is laid out in the direction its text starts in, so an Arabic
 * skill's list markers are at the right in an English app; each paragraph reads by its own first letter, code left to right.
 */
@Composable
internal fun SourceMarkdown(text: String, modifier: Modifier = Modifier) {
    InLayout(contentDirection(text) ?: LocalLayoutDirection.current) {
        Markdown(content = text, typography = sourceTypography(), modifier = modifier)
    }
}

/** The library's own prose styles, with Locus's code: the library's would be the system's monospace. */
@Composable
internal fun sourceTypography(): MarkdownTypography = ByContent(markdownTypography(code = LocusType.code, inlineCode = LocusType.code))

private data class ByContent(val base: MarkdownTypography) : MarkdownTypography by base {
    override val text = base.text.prose()
    override val code = base.code.copy(textDirection = TextDirection.Ltr, textAlign = TextAlign.Left)
    override val h1 = base.h1.prose()
    override val h2 = base.h2.prose()
    override val h3 = base.h3.prose()
    override val h4 = base.h4.prose()
    override val h5 = base.h5.prose()
    override val h6 = base.h6.prose()
    override val quote = base.quote.prose()
    override val paragraph = base.paragraph.prose()
    override val list = base.list.prose()
    override val table = base.table.prose()

    private fun TextStyle.prose() = copy(textDirection = TextDirection.Content)
}
