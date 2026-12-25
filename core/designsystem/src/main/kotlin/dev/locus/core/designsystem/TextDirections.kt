package dev.locus.core.designsystem

import dev.locus.core.model.startsRightToLeft
import dev.locus.core.model.hasRightToLeft
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection

/*
 * Which way text reads (docs/design/localization.md, "Right to left and digits"). Three kinds:
 * - Locus's own sentences follow the layout, which follows the app's language. Nothing to do.
 * - What people and models write follows its own first letter: [LocusType.body] and the Markdown styles, and
 *   [directedBy] for a name or a line in a row, which stays on the row's side.
 * - Code, commands, paths, addresses and keys read left to right everywhere: [LocusType.code], [LocusType.path], and
 *   [LeftToRight] around a block of it that scrolls or has columns.
 */

/** The direction [text] reads in, by its first letter, as [TextDirection.Content] decides it; null when it has no letters. */
fun contentDirection(text: CharSequence): LayoutDirection? =
    text.startsRightToLeft()?.let { if (it) LayoutDirection.Rtl else LayoutDirection.Ltr }

/** Whether [text] has a word of a right-to-left language, so that code beside it needs isolating. */
fun hasRightToLeftWords(text: CharSequence): Boolean = text.hasRightToLeft()

/**
 * This style for a line that may be in another language than the app: a chat's title, a file name, a model's id, a size.
 * It reads in its own direction (in an Arabic app "Fix the build (v2)." keeps its full stop at its end and "12k" its
 * order), and stays at the row's start, under the line above it.
 */
@Composable
@ReadOnlyComposable
fun TextStyle.directedBy(text: CharSequence): TextStyle = directedBy(text, LocalLayoutDirection.current)

internal fun TextStyle.directedBy(text: CharSequence, layout: LayoutDirection): TextStyle {
    val rtlText = text.hasRightToLeft()
    val rtlLayout = layout == LayoutDirection.Rtl
    // The usual case, a line in the app's own direction, is left alone.
    if (rtlText == rtlLayout && textDirection == TextDirection.Unspecified) return this
    val direction = when {
        textDirection != TextDirection.Unspecified -> textDirection
        rtlLayout -> TextDirection.Ltr
        else -> TextDirection.Content
    }
    return copy(textDirection = direction, textAlign = if (textAlign == TextAlign.Unspecified) startOf(layout) else textAlign)
}

/** The row's end side: `TextAlign.End` is the text's own end, which for a path or a size in an Arabic row is the wrong side. */
@Composable
@ReadOnlyComposable
fun layoutEnd(): TextAlign = if (LocalLayoutDirection.current == LayoutDirection.Rtl) TextAlign.Left else TextAlign.Right

private fun startOf(layout: LayoutDirection): TextAlign = if (layout == LayoutDirection.Rtl) TextAlign.Right else TextAlign.Left

/** [content] laid out left to right in every language: code that scrolls sideways, a diff's columns, a keyboard row, maths. */
@Composable
fun LeftToRight(content: @Composable () -> Unit) = InLayout(LayoutDirection.Ltr, content)

/** [content] laid out in [direction]: Locus's own words inside a [LeftToRight] block, back in the app's. */
@Composable
fun InLayout(direction: LayoutDirection, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalLayoutDirection provides direction, content = content)
}

/**
 * How far [LocusIcons.Disclosure] is turned beside something that opens under it: down when [open], else to the end,
 * where it points right as drawn and left in a right-to-left layout.
 */
@Composable
@ReadOnlyComposable
fun disclosureTurn(open: Boolean): Float = when {
    open -> DISCLOSURE_DOWN
    LocalLayoutDirection.current == LayoutDirection.Rtl -> DISCLOSURE_LEFT
    else -> 0f
}

private const val DISCLOSURE_DOWN = 90f
private const val DISCLOSURE_LEFT = 180f
