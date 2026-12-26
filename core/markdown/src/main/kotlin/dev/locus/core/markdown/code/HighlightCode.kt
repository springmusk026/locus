package dev.locus.core.markdown.code

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import dev.locus.core.designsystem.CodeColors

/** [code] in the colours of [language]. The text itself is never changed. */
fun highlightCode(code: String, language: CodeLanguage, dark: Boolean): AnnotatedString {
    val styles = codeStyles(CodeColors.of(dark))
    return scanCode(code, language).styled(code, 0, code.length, styles)
}

/** How each role is drawn, by [CodeRole.ordinal]: made once for a text, not for each of its lines. */
fun codeStyles(colors: CodeColors): List<SpanStyle> = CodeRole.entries.map { role ->
    SpanStyle(
        color = when (role) {
            CodeRole.Keyword -> colors.keyword
            CodeRole.Text -> colors.string
            CodeRole.Literal -> colors.literal
            CodeRole.Comment -> colors.comment
            CodeRole.Metadata -> colors.metadata
            CodeRole.Punctuation -> colors.punctuation
            CodeRole.Mark -> colors.mark
            CodeRole.Tag -> colors.tag
            CodeRole.Attribute -> colors.attribute
        },
    )
}

/**
 * The part of [code] from [start] until [end], coloured. It looks only at the pieces in that part, so a list can ask line
 * by line: cutting lines out of one long coloured text goes through all of its colours each time.
 */
fun CodeSpans.styled(code: String, start: Int, end: Int, styles: List<SpanStyle>): AnnotatedString {
    val spans = ArrayList<AnnotatedString.Range<SpanStyle>>()
    var i = firstAfter(start)
    while (i < size && start(i) < end) {
        spans += AnnotatedString.Range(styles[role(i).ordinal], maxOf(start(i), start) - start, minOf(end(i), end) - start)
        i++
    }
    return AnnotatedString(code.substring(start, end), spans)
}
