package dev.locus.core.designsystem

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign

/**
 * The main action of a screen or a [StateSurface], [Sizes.mainButton] tall. One per screen is filled; [tonal] is for one that
 * is always there and not what the screen is about (New task under a list). Stretch it with `Modifier.fillMaxWidth()`.
 *
 * The one thing that removes at the end of a sheet or page ("Remove provider") is [tonal] with [tone] Critical: a quiet
 * button with a red label, which opens a [ConfirmSheet]; the red button is there.
 */
@Composable
fun MainButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    busy: Boolean = false,
    tonal: Boolean = false,
    tone: Tone = Tone.Brand,
) = TallButton(ButtonSpec(label, onClick, modifier, icon, enabled, busy, tone = tone), tonal)

/**
 * Two answers to one question as one control: the [quiet] one, tonal, and the [main] one, filled and a little wider
 * (Deny, Allow; Undo all, Review changes; Open the run, Run again). It replaces an outlined and a filled button side by
 * side. Both are as tall as the taller; a long label wraps.
 *
 * At a large font they stack, the main one first, unless [stack] is false (an approval, where both have to stay in view).
 * [mainWeight] is the main one's width against the quiet one's.
 */
@Composable
fun JoinedButtons(quiet: ButtonSpec, main: ButtonSpec, modifier: Modifier = Modifier, mainWeight: Float = MAIN_WEIGHT, stack: Boolean = isLargeFont()) {
    if (stack) {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            TallButton(main, tonal = false, Modifier.fillMaxWidth())
            TallButton(quiet, tonal = true, Modifier.fillMaxWidth())
        }
    } else {
        val half = Sizes.mainButton / 2
        Row(modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
            TallButton(quiet, tonal = true, Modifier.weight(1f).fillMaxHeight(), joinedShapeAcross(0, 2, half))
            TallButton(main, tonal = false, Modifier.weight(mainWeight).fillMaxHeight(), joinedShapeAcross(1, 2, half))
        }
    }
}

/** Material's button of this height, drawn here because its own takes no long press. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TallButton(spec: ButtonSpec, tonal: Boolean, modifier: Modifier = Modifier, shape: Shape = TallShape) {
    val colors: ButtonColors = when {
        tonal && spec.tone == Tone.Critical -> ButtonDefaults.filledTonalButtonColors(contentColor = Locus.colors.onCriticalContainer)
        tonal -> ButtonDefaults.filledTonalButtonColors()
        // Red for what deletes or can't be undone.
        spec.tone == Tone.Critical -> ButtonDefaults.buttonColors(containerColor = Tone.Critical.color(), contentColor = MaterialTheme.colorScheme.surface)
        else -> ButtonDefaults.buttonColors()
    }
    val on = spec.enabled && !spec.busy
    Surface(
        modifier = modifier.then(spec.modifier),
        shape = shape,
        color = if (spec.enabled) colors.containerColor else colors.disabledContainerColor,
        contentColor = if (spec.enabled) colors.contentColor else colors.disabledContentColor,
    ) {
        Row(
            Modifier
                .combinedClickable(enabled = on, role = Role.Button, onLongClickLabel = spec.longClickLabel, onLongClick = spec.onLongClick, onClick = spec.onClick)
                .heightIn(min = Sizes.mainButton)
                .padding(TallPadding),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when {
                spec.busy -> InlineSpinner(Modifier.padding(end = Spacing.sm))
                spec.icon != null -> Icon(spec.icon, contentDescription = null, modifier = Modifier.padding(end = Spacing.sm).size(IconSize.medium))
            }
            Text(spec.label, style = LocusType.mainLabel, textAlign = TextAlign.Center)
        }
    }
}

/** Round ends on one line. A label of several lines keeps these corners instead of turning into a circle that cuts it. */
private val TallShape = RoundedCornerShape(Sizes.mainButton / 2)

private val TallPadding = PaddingValues(horizontal = Spacing.lg, vertical = Spacing.md)

/** Enough for the main answer to be the bigger one while a two-word quiet one still fits at 360dp. */
private const val MAIN_WEIGHT = 1.2f
