package dev.locus.core.designsystem

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics

// Colour is state (docs/design/design-system.md, "Look C parts"): amber, red and green fill a surface only while that
// state is true, one filled surface per state and screen, and the surface says the state in words too.

/**
 * The tone as a whole surface's colour: a [StateSurface], a piece of a [JoinedList]. Text on it is `onSurface`,
 * `onSurfaceVariant` or [Tone.onContainer], all at least 4.5:1 in every theme: Locus's own colours, Material You's and
 * pure black. Brand is the accent's container (`onPrimaryContainer` for its text), Neutral the plain card.
 */
@Composable
fun Tone.fill(): Color {
    val scheme = MaterialTheme.colorScheme
    val status = Locus.colors
    return remember(this, scheme, status) { stateFill(this, scheme, status) }
}

/**
 * [tone]'s fill for [scheme]: the state's own colour ([StatusColors.criticalFill] …), moved away from the text on it as far
 * as the least readable one needs. With Locus's own colours that is no distance; a wallpaper's greys may need some.
 */
internal fun stateFill(tone: Tone, scheme: ColorScheme, status: StatusColors): Color {
    val seed = when (tone) {
        Tone.Neutral -> return status.card
        Tone.Brand -> scheme.primaryContainer
        Tone.Live -> status.liveFill
        Tone.Caution -> status.cautionFill
        Tone.Critical -> status.criticalFill
        Tone.Info -> status.info.copy(alpha = Emphasis.toneContainer).compositeOver(scheme.background)
    }
    val texts = fillTexts(tone, scheme, status)
    val away = if (scheme.onSurface.luminance() > scheme.background.luminance()) Color(0xFF000000) else Color(0xFFFFFFFF)
    return (0..FILL_STEPS).asSequence().map { lerp(seed, away, it / FILL_STEPS.toFloat()) }
        .first { fill -> texts.all { ratio(it, fill) >= READABLE } || fill == away }
}

/** What is written on [tone]'s fill: text, and on a state's own colour also links and text buttons, in the accent. */
internal fun fillTexts(tone: Tone, scheme: ColorScheme, status: StatusColors): List<Color> = listOf(scheme.onSurface, scheme.onSurfaceVariant) + when (tone) {
    Tone.Live -> listOf(status.onLiveContainer, scheme.primary)
    Tone.Caution -> listOf(status.onCautionContainer, scheme.primary)
    Tone.Critical -> listOf(status.onCriticalContainer, scheme.primary)
    Tone.Info -> listOf(status.onInfoContainer, scheme.primary)
    Tone.Brand -> listOf(scheme.onPrimaryContainer)
    Tone.Neutral -> listOf(scheme.onSurface)
}

private fun ratio(a: Color, b: Color): Float {
    val x = a.luminance() + 0.05f
    val y = b.luminance() + 0.05f
    return maxOf(x, y) / minOf(x, y)
}

/** WCAG AA for text, with a hair to spare for rounding to 8 bits. */
private const val READABLE = 4.55f
private const val FILL_STEPS = 40

/**
 * The surface a screen is about, filled with what it says: a request (Caution), a failure (Critical), a finished job
 * (Live), the user's own choice (Brand: the model new chats use) or, with nothing to say, the card's colour (Neutral).
 * Starts with a [StateHeader]; ends with [JoinedButtons] or a [MainButton].
 *
 * Several of one state are one surface, never several: pass [index] and [count] and stack them, and they join.
 * [quietEnd] is for one that ends in a text button, which brings its own room below.
 */
@Composable
fun StateSurface(
    tone: Tone,
    modifier: Modifier = Modifier,
    index: Int = 0,
    count: Int = 1,
    quietEnd: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val side = if (isLargeFont()) Spacing.lg else Spacing.xl
    JoinedPiece(index, count, modifier, color = tone.fill(), corner = Radius.state) {
        Column(Modifier.fillMaxWidth().padding(start = side, end = side, top = side, bottom = if (quietEnd) Spacing.sm else side), content = content)
    }
}

/**
 * The top of a [StateSurface]: the state's [icon] in its shape, [label] over the [title] (the state in words with its time,
 * or whose request it is), and [below] under it for a result's facts. The title is a heading. [trailing] is one control
 * about the whole surface, such as a task's switch. At a large font the icon goes, so the words keep the width.
 */
@Composable
fun StateHeader(
    title: String,
    tone: Tone,
    modifier: Modifier = Modifier,
    label: String? = null,
    below: String? = null,
    icon: ImageVector? = null,
    shape: IconShape = tone.iconShape(),
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null && !isLargeFont()) {
            val room = Modifier.padding(end = Spacing.lg)
            // A Brand surface is the quiet container itself, so the shape on it is the accent.
            if (tone == Tone.Brand) {
                IconInShape(icon, MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimary, shape, IconSize.hero, room)
            } else {
                ShapedIcon(icon, room, tone, shape, IconSize.hero)
            }
        }
        Column(Modifier.weight(1f)) {
            if (label != null) Text(label, style = LocusType.label.directedBy(label), color = if (tone == Tone.Brand) MaterialTheme.colorScheme.onPrimaryContainer else tone.onContainer())
            Text(title, Modifier.semantics { heading() }, style = LocusType.screenTitle.directedBy(title))
            if (below != null) SupportingText(below, style = LocusType.rowSupporting)
        }
        if (trailing != null) Row(Modifier.padding(start = Spacing.md), verticalAlignment = Alignment.CenterVertically, content = trailing)
    }
}

/**
 * How a finished job went, as the first piece of the [JoinedList] of what it made: "44 tests passed" over "Done in
 * 5m 12s · 3 files changed", on the state's colour. The files follow as neutral pieces.
 */
fun JoinedListScope.resultHeader(title: String, below: String?, tone: Tone = Tone.Live, icon: ImageVector = LocusIcons.Check) =
    piece(color = { tone.fill() }) { StateHeader(title, tone, Modifier.padding(Spacing.lg), below = below, icon = icon) }

/**
 * A small filled surface for something that needs no answer, two side by side under the [StateSurface]: what runs now
 * (Neutral, with a [WorkingMark]) and what just finished (Live, with a small [ShapedIcon]). It reads as one button. [below] may
 * take two lines: `Modifier.height(IntrinsicSize.Max)` on the row and `fillMaxHeight()` on both keep the two the same height.
 */
@Composable
fun StateTile(title: String, below: String, tone: Tone, onClick: () -> Unit, modifier: Modifier = Modifier, mark: @Composable () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(Radius.joined),
        color = if (tone == Tone.Neutral) MaterialTheme.colorScheme.secondaryContainer else tone.fill(),
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(Modifier.padding(Spacing.lg)) {
            Row(Modifier.padding(bottom = Spacing.md).heightIn(min = Spacing.xxl), verticalAlignment = Alignment.CenterVertically) { mark() }
            Text(title, style = LocusType.rowTitleStrong.directedBy(title))
            SupportingText(below, maxLines = if (isLargeFont()) 3 else 2, style = LocusType.rowSupporting)
        }
    }
}
