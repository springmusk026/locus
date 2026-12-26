package dev.locus.core.designsystem

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/**
 * The colours of code: in chat, in Files and on a diff's lines. They are the Atom One colours, light and dark, as they
 * always were, except where one was too faint to read: each reaches 4.5:1 on the page, on a card, on a sheet, on [CodeSurface]
 * and on a diff's green and red lines (ContrastTest), by the same hue made darker (light) or lighter (dark).
 *
 * What isn't listed (names, operators) keeps the text's own colour.
 */
@Immutable
data class CodeColors(
    val keyword: Color,
    val string: Color,
    /** Numbers and colour values. */
    val literal: Color,
    val comment: Color,
    /** Annotations, decorators, a config file's `[section]`, PHP's `<?php`. */
    val metadata: Color,
    /** `. , : ;` */
    val punctuation: Color,
    /** Brackets and `= < > + - | &`. */
    val mark: Color,
    /** A tag's name in HTML and JSX. */
    val tag: Color = punctuation,
    /** A tag's attribute, a style's property, a setting's name. */
    val attribute: Color = literal,
) {
    companion object {
        fun of(dark: Boolean): CodeColors = if (dark) DarkCode else LightCode
    }
}

private val LightCode = CodeColors(
    keyword = Color(0xFFA426A2),
    string = Color(0xFF366D35),
    literal = Color(0xFF944C00),
    comment = Color(0xFF616161),
    metadata = Color(0xFF725E00),
    punctuation = Color(0xFFB9291B),
    mark = Color(0xFF2146FF),
)

private val DarkCode = CodeColors(
    keyword = Color(0xFFDA72E2),
    string = Color(0xFF89CA78),
    literal = Color(0xFFD19A66),
    comment = Color(0xFF949BA7),
    metadata = Color(0xFFE5C07B),
    punctuation = Color(0xFFF17285),
    mark = Color(0xFF2BBAC5),
)
